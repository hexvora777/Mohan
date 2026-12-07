package com.aura.aura_ui.zara.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.AuraTTSManager
import com.aura.aura_ui.services.WakeWordListeningService
import com.aura.aura_ui.voice.BargeInGate
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.zara.AudioTranscriber
import com.aura.aura_ui.zara.ZaraVoiceArbiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Gemini-Exclusive Multilingual Call Conversation Engine for ZARA AI.
 *
 * Design & Android 16 / Vivo OriginOS 6 honesty:
 * - Never alters Android `AudioManager.mode` (`CommAudio` is NOT called during cellular calls);
 *   Telecom `InCallService` owns call audio routing (`ROUTE_SPEAKER` during AI mode -> normal route
 *   on Human Takeover).
 * - Half-duplex + `BargeInGate` speech capture via `MicStream(VOICE_RECOGNITION)` + `AudioTranscriber`
 *   so ZARA never captures/transcribes its own voice as caller speech.
 * - If OS/HAL blocks mic capture during cellular `MODE_IN_CALL`, detects zero frames/refusal cleanly
 *   and transitions to `AI_PAUSED` prompting owner takeover rather than faking a conversation.
 */
object ZaraCallAssistantEngine {

    private const val TAG = "ZaraCallEngine"
    private const val END_CALL_MARKER = "[END_CALL]"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var activeSessionId: String? = null
    @Volatile private var loopJob: Job? = null
    @Volatile private var ttsManager: AuraTTSManager? = null
    @Volatile private var wakeWordWasRunningBeforeCall = false

    fun startSession(context: Context, callSessionId: String) {
        val app = context.applicationContext
        if (activeSessionId == callSessionId && loopJob?.isActive == true) {
            Log.d(TAG, "Ignoring duplicate startSession for $callSessionId")
            return
        }
        stopSession(reason = "restart_for_new_session")
        activeSessionId = callSessionId

        // Yield WakeWord microphone cleanly so there is zero mic contention during a call.
        if (com.aura.aura_ui.data.preferences.ThemeManager.enableWakeWord.value) {
            wakeWordWasRunningBeforeCall = true
            runCatching { WakeWordListeningService.stop(app) }
        }

        val config = ZaraCallConfigStore.get(app)
        if (config.audioRoutePreference == CallAudioRoutePreference.SPEAKERPHONE_ASSISTED) {
            ZaraCallSessionManager.requestSpeakerForAiMode()
        }

        loopJob = scope.launch {
            runConversationLoop(app, callSessionId)
        }
    }

    fun stopSession(reason: String) {
        activeSessionId = null
        loopJob?.cancel()
        loopJob = null
        runCatching { ttsManager?.stop() }
        ZaraVoiceArbiter.clearAll()
        ZaraCallSessionManager.updateSessionState {
            if (it.ttsSpeaking) it.copy(ttsSpeaking = false) else it
        }
        Log.d(TAG, "AI Call Engine stopped: $reason")
    }

    private suspend fun runConversationLoop(context: Context, sessionId: String) {
        val tts = ensureTts(context).apply { setCallAudioUsage(true) }
        val config = ZaraCallConfigStore.get(context)
        val caps = CallAudioCapabilityProbe.inspect(context)
        val snap0 = ZaraCallSessionManager.session.value
        val startLang = snap0.detectedLanguage.ifBlank { "Tamil" }

        if (!caps.hasRecordAudio || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    audioPathMode = caps.audioPathMode,
                    errorDetails = "RECORD_AUDIO permission missing",
                    statusNote = "Microphone permission needed — tap Take Over to talk normally.",
                )
            }
            return
        }

        // Wait briefly for TextToSpeech binder warmup on first boot
        delay(280L)
        if (!isSessionStillAiActive(sessionId)) return

        // Step 1: Transparent AI Introduction (cannot impersonate owner)
        val greeting = ZaraCallPolicyLogic.buildInitialGreeting(
            ownerName = config.ownerPreferredName,
            language = startLang,
            includeIntro = config.callerIntroductionEnabled,
        )
        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.AI_INTRODUCTION,
                audioPathMode = caps.audioPathMode,
                statusNote = "Introducing ZARA AI Assistant…",
            )
        }
        ZaraCallSessionManager.appendTranscriptTurn("zara", greeting, startLang)
        speakAndWait(tts, greeting, startLang, config.selectedVoiceId, sessionId)
        if (!isSessionStillAiActive(sessionId)) return

        val history = mutableListOf<Pair<String, String>>()
        history += "assistant" to greeting

        var consecutiveCaptureFailures = 0
        var emptyTurns = 0
        val contactHints = AudioTranscriber.safeContactNameHints(context)

        // Step 2: Continuous Multilingual Gemini Call Loop
        while (scope.isActive && isSessionStillAiActive(sessionId)) {
            val currentSnap = ZaraCallSessionManager.session.value
            var activeLang = currentSnap.detectedLanguage

            ZaraCallSessionManager.updateSessionState {
                it.copy(state = CallSessionState.LISTENING, statusNote = "Listening (${it.audioPathMode.title})…")
            }

            val capture = captureSingleCallerUtterance(context, sessionId)
            if (!isSessionStillAiActive(sessionId)) break

            when (capture) {
                is CaptureResult.HardwareBlocked -> {
                    consecutiveCaptureFailures++
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(
                            state = CallSessionState.AI_PAUSED,
                            audioPathMode = CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED,
                            errorDetails = capture.reason,
                            statusNote = "Device/OS blocked call audio capture (${capture.reason}). Tap TAKE OVER to speak normally.",
                        )
                    }
                    break
                }
                is CaptureResult.Silence -> {
                    emptyTurns++
                    if (emptyTurns >= 3) {
                        val checkIn = if (activeLang.contains("Tamil", ignoreCase = true) || activeLang.contains("Tanglish", ignoreCase = true)) {
                            "நீங்கள் பேசுவது தெளிவாகக் கேட்கவில்லை. பிறகு அழைக்கவும் அல்லது சற்று சத்தமாகப் பேசவும்."
                        } else {
                            "I could not hear any speech clearly on this call path. Please leave a message shortly or try calling again."
                        }
                        ZaraCallSessionManager.appendTranscriptTurn("zara", checkIn, activeLang)
                        speakAndWait(tts, checkIn, activeLang, config.selectedVoiceId, sessionId)
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(
                                state = CallSessionState.AI_PAUSED,
                                statusNote = "No caller audio received — tap TAKE OVER or End Call.",
                            )
                        }
                        break
                    }
                    continue
                }
                is CaptureResult.CapturedPcm -> {
                    consecutiveCaptureFailures = 0
                    emptyTurns = 0
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.TRANSCRIBING, statusNote = "Transcribing caller speech…")
                    }

                    val transcript = AudioTranscriber.transcribeMultilingualCallSpeech(context, capture.pcm, contactHints)
                    if (!isSessionStillAiActive(sessionId)) break
                    if (transcript.isNullOrBlank()) {
                        val clarify = if (activeLang.contains("Tamil", ignoreCase = true) || activeLang.contains("Tanglish", ignoreCase = true)) {
                            "மன்னிக்கவும், சரியாகக் கேட்கவில்லை. மீண்டும் ஒரு முறை சொல்ல முடியுமா?"
                        } else {
                            "Sorry, I didn't catch that clearly. Could you please repeat that?"
                        }
                        ZaraCallSessionManager.appendTranscriptTurn("zara", clarify, activeLang)
                        speakAndWait(tts, clarify, activeLang, config.selectedVoiceId, sessionId)
                        continue
                    }

                    // Owner Takeover voice shortcut check ("ZARA, naan pesuren" / "Stop AI call" / "Give me the call")
                    if (config.humanTakeoverShortcutEnabled && ZaraCallPolicyLogic.isOwnerTakeoverPhrase(transcript)) {
                        ZaraCallSessionManager.takeOverCall(context, triggerSource = "voice_command")
                        break
                    }

                    // Adaptive Language Identification
                    if (config.adaptiveLanguage) {
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(state = CallSessionState.LANGUAGE_DETECTION, statusNote = "Detecting language…")
                        }
                        activeLang = ZaraCallPolicyLogic.detectCallerLanguage(transcript, currentSnap.detectedLanguage)
                    }

                    val safeCallerText = ZaraCallPolicyLogic.redactSensitiveCallText(transcript)
                    ZaraCallSessionManager.appendTranscriptTurn("caller", safeCallerText, activeLang)
                    history += "user" to safeCallerText

                    // Gemini Online Reasoning (with controlled 1x reconnect/retry on failure)
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.GEMINI_PROCESSING, statusNote = "Gemini thinking ($activeLang)…")
                    }

                    val updatedSnap = ZaraCallSessionManager.session.value
                    val sysPrompt = ZaraCallPolicyLogic.buildCallSystemPrompt(
                        ownerName = config.ownerPreferredName,
                        approvedNotes = config.approvedOwnerNotes,
                        language = activeLang,
                        purposeHint = updatedSnap.purpose,
                        config = config,
                    )

                    var reply = queryGeminiWithControlledRecovery(context, sessionId, history, sysPrompt, activeLang)
                    if (!isSessionStillAiActive(sessionId)) break

                    if (reply == null) {
                        val fallbackMsg = if (activeLang.contains("Tamil", ignoreCase = true) || activeLang.contains("Tanglish", ignoreCase = true)) {
                            "மன்னிக்கவும், AI இணைப்பு துண்டிக்கப்பட்டது. அழைப்பு தொடர்கிறது; உரிமையாளர் அழைப்பை ஏற்கலாம்."
                        } else {
                            "I'm having trouble connecting to my AI service right now. Keeping the call connected so the owner can take over."
                        }
                        ZaraCallSessionManager.appendTranscriptTurn("zara", fallbackMsg, activeLang)
                        speakAndWait(tts, fallbackMsg, activeLang, config.selectedVoiceId, sessionId)
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(
                                state = CallSessionState.AI_PAUSED,
                                geminiConnected = false,
                                statusNote = "Gemini disconnected — tap TAKE OVER to talk normally.",
                            )
                        }
                        break
                    }

                    val shouldEndCall = reply.contains(END_CALL_MARKER)
                    val cleanReply = ZaraCallPolicyLogic.redactSensitiveCallText(reply.replace(END_CALL_MARKER, "").trim())
                    history += "assistant" to cleanReply

                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.GENERATING_SPEECH, geminiConnected = true, statusNote = "Preparing voice reply…")
                    }
                    ZaraCallSessionManager.appendTranscriptTurn("zara", cleanReply, activeLang)

                    val spokeCleanly = speakAndWait(tts, cleanReply, activeLang, config.selectedVoiceId, sessionId)
                    if (!isSessionStillAiActive(sessionId)) break
                    if (shouldEndCall && spokeCleanly) {
                        delay(400L)
                        ZaraCallSessionManager.endCall()
                        break
                    }
                }
            }
        }
    }

    private suspend fun queryGeminiWithControlledRecovery(
        context: Context,
        sessionId: String,
        history: List<Pair<String, String>>,
        systemPrompt: String,
        activeLang: String,
    ): String? {
        for (attempt in 0..1) {
            if (!isSessionStillAiActive(sessionId)) return null
            val brain = BrainChat.resolve(context) ?: return null
            val res = BrainChat.completeMessagesDetailed(
                brain = brain,
                messages = history.takeLast(12),
                systemPrompt = systemPrompt,
                temperature = 0.45,
                maxTokens = 240,
                httpClient = http,
            )
            when (res) {
                is BrainChat.BrainResult.Success -> return res.text
                is BrainChat.BrainResult.Failure -> {
                    Log.w(TAG, "Gemini call attempt=${attempt + 1} failed: ${res.kind}")
                    if (attempt == 0 && isSessionStillAiActive(sessionId)) {
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(state = CallSessionState.RECONNECTING, geminiConnected = false, statusNote = "Reconnecting to Gemini…")
                        }
                        delay(1_100L)
                    }
                }
            }
        }
        return null
    }

    private sealed interface CaptureResult {
        data class CapturedPcm(val pcm: ByteArray) : CaptureResult
        data object Silence : CaptureResult
        data class HardwareBlocked(val reason: String) : CaptureResult
    }

    private suspend fun captureSingleCallerUtterance(context: Context, sessionId: String): CaptureResult {
        val pcmBuffer = ByteArrayOutputStream()
        var speechStarted = false
        var speechEnded = false
        var nonEmptyChunks = 0
        val gate = BargeInGate()

        return suspendCancellableCoroutine { cont ->
            var mic: MicStream? = null
            var timeoutJob: Job? = null

            fun finishOnce(result: CaptureResult) {
                timeoutJob?.cancel()
                runCatching { mic?.stop() }
                if (cont.isActive) cont.resume(result)
            }

            mic = MicStream(
                context = context,
                scope = scope,
                onChunk = { pcm, events, _ ->
                    if (!isSessionStillAiActive(sessionId)) {
                        finishOnce(CaptureResult.Silence)
                        return@MicStream
                    }
                    nonEmptyChunks++
                    val hasVoice = events.any { it is SpeechEvent.SpeechStart || it is SpeechEvent.SpeechEnd } ||
                        AudioTranscriber.hasAudibleSpeechEnergy(pcm)
                    if (events.any { it is SpeechEvent.SpeechStart } || hasVoice) {
                        speechStarted = true
                        pcmBuffer.write(pcm)
                    } else if (speechStarted) {
                        pcmBuffer.write(pcm)
                    }
                    if (speechStarted && events.any { it is SpeechEvent.SpeechEnd }) {
                        speechEnded = true
                        val bytes = pcmBuffer.toByteArray()
                        if (bytes.size >= MicStream.RATE / 4) {
                            finishOnce(CaptureResult.CapturedPcm(bytes))
                        }
                    } else if (pcmBuffer.size() >= MicStream.RATE * 2 * 14) {
                        // Max 14 seconds per caller turn
                        finishOnce(CaptureResult.CapturedPcm(pcmBuffer.toByteArray()))
                    }
                },
                audioSource = android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )

            val started = mic.start()
            if (!started) {
                finishOnce(CaptureResult.HardwareBlocked("AudioRecord blocked or busy in MODE_IN_CALL"))
                return@suspendCancellableCoroutine
            }

            timeoutJob = scope.launch {
                delay(11_000L)
                if (!cont.isActive) return@launch
                if (nonEmptyChunks == 0) {
                    finishOnce(CaptureResult.HardwareBlocked("Zero microphone frames during active cellular call (OEM/OS capture policy)"))
                } else {
                    val bytes = pcmBuffer.toByteArray()
                    if (speechStarted && bytes.size >= MicStream.RATE / 4) {
                        finishOnce(CaptureResult.CapturedPcm(bytes))
                    } else {
                        finishOnce(CaptureResult.Silence)
                    }
                }
            }

            cont.invokeOnCancellation {
                timeoutJob?.cancel()
                runCatching { mic.stop() }
            }
        }
    }

    private suspend fun speakAndWait(
        tts: AuraTTSManager,
        text: String,
        language: String,
        voiceId: String,
        sessionId: String,
    ): Boolean {
        if (!isSessionStillAiActive(sessionId)) return false
        ZaraCallSessionManager.updateSessionState {
            it.copy(state = CallSessionState.SPEAKING, ttsSpeaking = true, statusNote = "ZARA speaking ($language)…")
        }
        val completed = withTimeoutOrNull(25_000L) {
            suspendCancellableCoroutine { cont ->
                tts.speakCallAdaptive(
                    text = text,
                    languageLabel = language,
                    preferredVoiceId = voiceId,
                    onStart = {
                        if (!isSessionStillAiActive(sessionId)) {
                            tts.stop()
                        }
                    },
                    onCompleteStatus = { ok ->
                        if (cont.isActive) cont.resume(ok)
                    },
                )
                cont.invokeOnCancellation { tts.stop() }
            }
        } ?: false
        ZaraCallSessionManager.updateSessionState { it.copy(ttsSpeaking = false) }
        return completed
    }

    fun finalizeAndSaveSummary(
        context: Context,
        snap: CallSessionSnapshot,
        cause: DisconnectCause?,
    ) {
        val app = context.applicationContext
        runCatching { ttsManager?.setCallAudioUsage(false) }

        if (wakeWordWasRunningBeforeCall) {
            wakeWordWasRunningBeforeCall = false
            runCatching { WakeWordListeningService.start(app) }
        }

        val config = ZaraCallConfigStore.get(app)
        if (!config.saveCallSummary || snap.callSessionId.isBlank()) return

        val callerLines = snap.transcriptTurns.filter { it.speaker == "caller" }.map { it.text }
        val capturedMsg = callerLines.takeIf { it.isNotEmpty() }?.joinToString(" | ")
        val callbackHint = callerLines.firstOrNull { line ->
            val low = line.lowercase(Locale.ROOT)
            low.contains("call") || low.contains("evening") || low.contains("morning") || low.contains("tomorrow") || low.contains("naalaikku") || low.contains("மணிக்கு")
        }
        val endTs = System.currentTimeMillis()
        val measuredDuration = if (snap.connectedAtMs > 0L) ((endTs - snap.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L

        val summaryText = buildString {
            append("${snap.purpose.label} from ${snap.callerName}")
            if (snap.humanTakeover) append(" (Owner took over)")
            if (!capturedMsg.isNullOrBlank()) append(": $capturedMsg")
            else if (snap.aiDisabledReason != null) append(" (${snap.aiDisabledReason})")
            else append(" (${cause?.label ?: "Ended"})")
        }

        val record = CallSummaryRecord(
            callId = snap.callSessionId,
            callerName = snap.callerName.ifBlank { "Unknown Caller" },
            callerNumberMasked = ZaraCallPolicyLogic.maskPhoneNumberForStorage(snap.callerNumber),
            callerIdentityConfidence = snap.identityConfidence.label,
            direction = snap.direction.name,
            detectedLanguage = snap.detectedLanguage,
            purpose = snap.purpose.label,
            urgency = snap.urgency.label,
            summary = summaryText,
            messageCaptured = capturedMsg,
            callbackRequested = callbackHint,
            aiHandlingStatus = when {
                snap.humanTakeover -> "AI Answered -> Owner Takeover"
                snap.aiActiveForCall && snap.transcriptTurns.any { it.speaker == "zara" } -> "Handled by ZARA AI"
                snap.aiDisabledReason != null -> "Skipped (${snap.aiDisabledReason})"
                else -> "Normal Call"
            },
            audioPathMode = snap.audioPathMode.title,
            durationSeconds = measuredDuration,
            startedAtMs = snap.startedAtMs,
            endedAtMs = endTs,
            transcriptLines = snap.transcriptTurns,
        )
        ZaraCallHistoryStore.saveRecord(app, record, saveTranscript = config.saveFullTranscript)
        ZaraCallService.postCallSummaryNotification(app, record)
    }

    private fun ensureTts(context: Context): AuraTTSManager =
        ttsManager ?: AuraTTSManager(context.applicationContext).also { ttsManager = it }

    private fun isSessionStillAiActive(sessionId: String): Boolean {
        val snap = ZaraCallSessionManager.session.value
        return activeSessionId == sessionId &&
            snap.callSessionId == sessionId &&
            snap.aiActiveForCall &&
            !snap.humanTakeover &&
            snap.state !in setOf(CallSessionState.IDLE, CallSessionState.HUMAN_TAKEOVER, CallSessionState.AI_PAUSED, CallSessionState.ENDING, CallSessionState.COMPLETED, CallSessionState.FAILED)
    }
}
