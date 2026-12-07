package com.aura.aura_ui.zara.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.conversation.CompanionConfig
import com.aura.aura_ui.agent.conversation.LiveModelResolver
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.PcmStreamPlayer
import com.aura.aura_ui.services.WakeWordListeningService
import com.aura.aura_ui.voice.GeminiVoiceCatalog
import com.aura.aura_ui.voice.GeminiVoicePreview
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.VoiceIo
import com.aura.aura_ui.voice.live.LiveVoice
import com.aura.aura_ui.voice.live.LiveWire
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
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Gemini Live & Native Gemini Audio Call Conversation Engine for ZARA AI.
 *
 * Uses ZARA's existing Gemini Live architecture ([LiveVoice] + [LiveWire] + [PcmStreamPlayer])
 * and dynamically resolves supported models via [LiveModelResolver] so ZARA speaks using the
 * selected male/female Gemini Live voice (`prebuiltVoiceConfig.voiceName`), NEVER substituting
 * unrelated Android default TextToSpeech voices for Gemini responses.
 *
 * Android 16 / Vivo OriginOS 6 audio routing honesty:
 * - Does not alter `AudioManager.mode` (`manageCommAudio = false`); Telecom's `InCallService`
 *   owns `MODE_IN_CALL` and audio routing (`ROUTE_SPEAKER` -> owner route on Take Over).
 * - Monitors actual mic frame delivery (`onMicCaptureBlocked` / zero-frame watchdog) and surfaces
 *   `AI_PAUSED` honestly if OS/HAL blocks concurrent mic capture during a SIM call.
 */
object ZaraCallAssistantEngine {

    private const val TAG = "ZaraCallEngine"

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
    @Volatile private var activeLiveVoice: LiveVoice? = null
    @Volatile private var activeRestPlayer: PcmStreamPlayer? = null
    @Volatile private var wakeWordWasRunningBeforeCall = false

    fun startSession(context: Context, callSessionId: String) {
        val app = context.applicationContext
        if (activeSessionId == callSessionId && loopJob?.isActive == true) {
            Log.d(TAG, "Ignoring duplicate startSession for $callSessionId")
            return
        }
        stopSession(reason = "restart_for_new_session")
        activeSessionId = callSessionId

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
        runCatching { activeLiveVoice?.close() }
        activeLiveVoice = null
        runCatching { activeRestPlayer?.interrupt() }
        activeRestPlayer = null
        ZaraVoiceArbiter.clearAll()
        ZaraCallSessionManager.updateSessionState {
            if (it.ttsSpeaking) it.copy(ttsSpeaking = false) else it
        }
        Log.d(TAG, "Gemini Live Call Engine stopped: $reason")
    }

    private suspend fun runConversationLoop(context: Context, sessionId: String) {
        val config = ZaraCallConfigStore.get(context)
        val caps = CallAudioCapabilityProbe.inspect(context)
        val companion = CompanionConfig(context)
        val apiKey = companion.byokKey()?.takeIf { it.isNotBlank() }
            ?: BrainChat.resolve(context)?.apiKey?.takeIf { it.isNotBlank() }
        val selectedVoice = GeminiVoiceCatalog.normalize(config.selectedVoiceId)
        val voiceLabel = GeminiVoiceCatalog.labelFor(selectedVoice)

        if (!caps.hasRecordAudio || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    audioPathMode = caps.audioPathMode,
                    errorDetails = "RECORD_AUDIO permission missing",
                    statusNote = "Microphone permission needed — tap TAKE OVER to speak normally.",
                )
            }
            return
        }

        if (apiKey.isNullOrBlank()) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    geminiConnected = false,
                    audioPathMode = caps.audioPathMode,
                    errorDetails = "Gemini API key missing",
                    statusNote = "Add your Gemini API key in Settings — tap TAKE OVER to talk normally.",
                )
            }
            return
        }

        if (!AudioTranscriber.hasNetwork(context)) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    geminiConnected = false,
                    audioPathMode = caps.audioPathMode,
                    errorDetails = "No active internet connection",
                    statusNote = "Offline: Gemini Live voice requires internet — tap TAKE OVER.",
                )
            }
            return
        }

        val snap0 = ZaraCallSessionManager.session.value
        val startLang = snap0.detectedLanguage.ifBlank { "Tamil" }

        // Dynamically inspect models exposed on the user's Gemini key (never hardcode unavailable model/voice)
        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.GEMINI_PROCESSING,
                audioPathMode = caps.audioPathMode,
                statusNote = "Connecting Gemini Live ($voiceLabel)…",
            )
        }
        val advertisedLiveModels = LiveModelResolver.listModels(apiKey, "bidiGenerateContent", http)
        val liveModelName = LiveModelResolver.pickLiveModel(advertisedLiveModels) ?: LiveWire.MODEL

        // Path A: Genuine Gemini Live Bidirectional WebSocket Native Audio (`LiveVoice` direct mode)
        val liveRan = runWithGeminiLive(
            context = context,
            sessionId = sessionId,
            apiKey = apiKey,
            voiceName = selectedVoice,
            voiceLabel = voiceLabel,
            liveModelName = liveModelName,
            startLang = startLang,
            config = config,
            caps = caps,
        )

        if (liveRan || !isSessionStillAiActive(sessionId)) {
            return
        }

        // Path B: Gemini Native Audio TTS (`generateContent` 24kHz PCM via `PcmStreamPlayer`) + Gemini BrainChat
        // Uses the EXACT same selected male/female Gemini voice — zero Android default TTS substitution!
        Log.i(TAG, "Bidi Gemini Live unavailable on key/network ($liveModelName); switching to Gemini Native Audio TTS ($voiceLabel)")
        runWithGeminiNativeTtsFallback(
            context = context,
            sessionId = sessionId,
            apiKey = apiKey,
            voiceName = selectedVoice,
            voiceLabel = voiceLabel,
            startLang = startLang,
            config = config,
            caps = caps,
        )
    }

    /**
     * Primary path: connects ZARA's existing [LiveVoice] WebSocket in `directConversation = true`
     * mode with `manageCommAudio = false` so Telecom keeps ownership of `MODE_IN_CALL`.
     * Returns `true` if a genuine Live session opened and ran until call end/takeover/disconnect,
     * or `false` if Live handshake failed cleanly so Path B (Gemini Native TTS) can take over.
     */
    private suspend fun runWithGeminiLive(
        context: Context,
        sessionId: String,
        apiKey: String,
        voiceName: String,
        voiceLabel: String,
        liveModelName: String,
        startLang: String,
        config: ZaraCallConfig,
        caps: CallPlatformCapabilities,
    ): Boolean {
        val sysInstruction = ZaraCallPolicyLogic.buildCallLiveSystemInstruction(
            ownerName = config.ownerPreferredName,
            approvedNotes = config.approvedOwnerNotes,
            initialLanguage = startLang,
            adaptiveLanguage = config.adaptiveLanguage,
            includeIntro = config.callerIntroductionEnabled,
        )

        val micBlockedSignal = AtomicBoolean(false)
        val liveLostSignal = AtomicBoolean(false)
        val sessionEndedLatch = kotlinx.coroutines.CompletableDeferred<Unit>()
        var lastLoggedZaraWords = ""
        var currentZaraBuffer = ""

        val listener = object : VoiceIo.Listener {
            override fun onUserSpeech(started: Boolean) {
                if (!isSessionStillAiActive(sessionId)) return
                if (started) {
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.LISTENING, statusNote = "Caller speaking ($voiceLabel)…")
                    }
                }
            }

            override fun onHearing(partial: String) {
                if (!isSessionStillAiActive(sessionId)) return
                val safePartial = ZaraCallPolicyLogic.redactSensitiveCallText(partial)
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        state = CallSessionState.TRANSCRIBING,
                        currentCallerTranscript = safePartial,
                        statusNote = "Listening ($voiceLabel)…",
                    )
                }
            }

            override fun onHeard(text: String) {
                if (!isSessionStillAiActive(sessionId)) return
                val clean = text.trim()
                if (clean.isEmpty()) return

                // Instant Human Takeover voice trigger
                if (config.humanTakeoverShortcutEnabled && ZaraCallPolicyLogic.isOwnerTakeoverPhrase(clean)) {
                    ZaraCallSessionManager.takeOverCall(context, triggerSource = "voice_command")
                    sessionEndedLatch.complete(Unit)
                    return
                }

                val snapNow = ZaraCallSessionManager.session.value
                val detectedLang = if (config.adaptiveLanguage) {
                    ZaraCallPolicyLogic.detectCallerLanguage(clean, snapNow.detectedLanguage)
                } else {
                    snapNow.detectedLanguage
                }
                val safeCaller = ZaraCallPolicyLogic.redactSensitiveCallText(clean)
                ZaraCallSessionManager.appendTranscriptTurn("caller", safeCaller, detectedLang)
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        state = CallSessionState.GEMINI_PROCESSING,
                        geminiConnected = true,
                        statusNote = "Gemini Live responding ($detectedLang · $voiceLabel)…",
                    )
                }
            }

            override fun onSpeaking(words: String) {
                if (!isSessionStillAiActive(sessionId)) return
                currentZaraBuffer = words
                val cleanVisible = ZaraCallPolicyLogic.redactSensitiveCallText(
                    words.replace(ZaraCallPolicyLogic.END_CALL_TAG, "").trim(),
                )
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        state = CallSessionState.SPEAKING,
                        ttsSpeaking = true,
                        geminiConnected = true,
                        currentZaraResponse = cleanVisible,
                        statusNote = "ZARA speaking ($voiceLabel · ${it.audioPathMode.title})…",
                    )
                }
            }

            override fun onSpokenWithReason(completed: Boolean, reason: String) {
                if (!isSessionStillAiActive(sessionId)) {
                    sessionEndedLatch.complete(Unit)
                    return
                }
                val rawSpoken = currentZaraBuffer.trim()
                val shouldHangUp = rawSpoken.contains(ZaraCallPolicyLogic.END_CALL_TAG)
                val cleanSpoken = ZaraCallPolicyLogic.redactSensitiveCallText(
                    rawSpoken.replace(ZaraCallPolicyLogic.END_CALL_TAG, "").trim(),
                )
                if (cleanSpoken.isNotBlank() && cleanSpoken != lastLoggedZaraWords) {
                    lastLoggedZaraWords = cleanSpoken
                    val lang = ZaraCallSessionManager.session.value.detectedLanguage
                    ZaraCallSessionManager.appendTranscriptTurn("zara", cleanSpoken, lang)
                }
                currentZaraBuffer = ""
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        ttsSpeaking = false,
                        state = if (shouldHangUp && completed) CallSessionState.ENDING else CallSessionState.LISTENING,
                        statusNote = if (shouldHangUp && completed) "Call complete — disconnecting…" else "Listening ($voiceLabel)…",
                    )
                }
                if (shouldHangUp && completed) {
                    scope.launch {
                        delay(350L)
                        ZaraCallSessionManager.endCall()
                        sessionEndedLatch.complete(Unit)
                    }
                }
            }

            override fun onBargeInEvaluated(confirmed: Boolean, reason: String) {
                if (confirmed && isSessionStillAiActive(sessionId)) {
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(
                            state = CallSessionState.CALLER_INTERRUPTION,
                            ttsSpeaking = false,
                            statusNote = "Caller interrupted — listening…",
                        )
                    }
                }
            }

            override fun onReconnecting(reason: String) {
                if (!isSessionStillAiActive(sessionId)) return
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        state = CallSessionState.RECONNECTING,
                        geminiConnected = false,
                        statusNote = "Reconnecting Gemini Live ($reason)…",
                    )
                }
            }

            override fun onReconnected() {
                if (!isSessionStillAiActive(sessionId)) return
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        geminiConnected = true,
                        audioPathMode = caps.audioPathMode,
                    )
                }
            }

            override fun onTrouble(message: String) {
                Log.w(TAG, "LiveVoice trouble: $message")
                if (message.startsWith("LIVE_LINK_LOST")) {
                    liveLostSignal.set(true)
                    sessionEndedLatch.complete(Unit)
                } else if (!isSessionStillAiActive(sessionId)) {
                    sessionEndedLatch.complete(Unit)
                }
            }
        }

        val liveVoice = LiveVoice(
            context = context,
            apiKey = apiKey,
            voiceName = voiceName,
            vocabulary = {
                (listOf("Zara", "Mohan", "callback", "delivery", "meeting", "vanakkam") +
                    AudioTranscriber.safeContactNameHints(context)).distinct().take(60)
            },
            scope = scope,
            listener = listener,
            modelName = liveModelName,
            systemInstruction = sysInstruction,
            directConversation = true,
            manageCommAudio = false,
            micAudioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            audioUsageOverride = AudioAttributes.USAGE_VOICE_COMMUNICATION,
            onMicCaptureBlocked = { reason ->
                micBlockedSignal.set(true)
                ZaraCallSessionManager.updateSessionState {
                    it.copy(
                        state = CallSessionState.AI_PAUSED,
                        audioPathMode = CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED,
                        errorDetails = reason,
                        statusNote = "OS/DSP blocked call audio capture ($reason). Tap TAKE OVER to speak normally.",
                    )
                }
                sessionEndedLatch.complete(Unit)
            },
        )

        activeLiveVoice = liveVoice
        val opened = runCatching { liveVoice.open() }.getOrDefault(false)
        if (!opened || !isSessionStillAiActive(sessionId)) {
            runCatching { liveVoice.close() }
            if (activeLiveVoice === liveVoice) activeLiveVoice = null
            return false
        }

        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.AI_INTRODUCTION,
                geminiConnected = true,
                audioPathMode = caps.audioPathMode,
                statusNote = "Gemini Live connected ($voiceLabel)",
            )
        }

        // Open continuous half-duplex/barge-in caller audio stream first, then speak Live AI greeting
        liveVoice.listen(true)
        val greetingTrigger = ZaraCallPolicyLogic.buildInitialGreeting(
            ownerName = config.ownerPreferredName,
            language = startLang,
            includeIntro = config.callerIntroductionEnabled,
        )
        liveVoice.sendConversationTurn(
            "The cellular call just connected. Greet the caller now in a natural warm tone using \"$greetingTrigger\" (in your selected voice, concisely as AI assistant).",
        )

        // Wait cleanly until Human Takeover, Call Ended, OS audio block, or persistent link loss
        while (scope.isActive && isSessionStillAiActive(sessionId) && !sessionEndedLatch.isCompleted) {
            delay(400L)
        }

        runCatching { liveVoice.close() }
        if (activeLiveVoice === liveVoice) activeLiveVoice = null

        if (liveLostSignal.get() && isSessionStillAiActive(sessionId)) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    geminiConnected = false,
                    statusNote = "Gemini Live disconnected — tap TAKE OVER to talk normally.",
                )
            }
        }
        return !micBlockedSignal.get()
    }

    /**
     * Secondary path when `bidiGenerateContent` is unavailable on the key:
     * Gemini STT (`AudioTranscriber`) + Gemini Reasoning (`BrainChat`) + Gemini Native 24kHz PCM TTS
     * (`GeminiVoicePreview.synthesizePcm` -> [PcmStreamPlayer]) preserving exact selected male/female voice.
     * NEVER substitutes unrelated Android default `TextToSpeech`.
     */
    private suspend fun runWithGeminiNativeTtsFallback(
        context: Context,
        sessionId: String,
        apiKey: String,
        voiceName: String,
        voiceLabel: String,
        startLang: String,
        config: ZaraCallConfig,
        caps: CallPlatformCapabilities,
    ) {
        val player = PcmStreamPlayer(audioUsageOverride = AudioAttributes.USAGE_VOICE_COMMUNICATION).also {
            activeRestPlayer = it
        }
        val greeting = ZaraCallPolicyLogic.buildInitialGreeting(
            ownerName = config.ownerPreferredName,
            language = startLang,
            includeIntro = config.callerIntroductionEnabled,
        )
        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.AI_INTRODUCTION,
                audioPathMode = caps.audioPathMode,
                statusNote = "Gemini Native Audio speaking ($voiceLabel)…",
            )
        }
        ZaraCallSessionManager.appendTranscriptTurn("zara", greeting, startLang)
        val greetOk = speakGeminiNativePcm(context, player, apiKey, voiceName, voiceLabel, greeting, sessionId)
        if (!greetOk && isSessionStillAiActive(sessionId)) {
            ZaraCallSessionManager.updateSessionState {
                it.copy(
                    state = CallSessionState.AI_PAUSED,
                    geminiConnected = false,
                    errorDetails = "Gemini Native Audio synthesis unavailable on API key/network",
                    statusNote = "Gemini Native Audio unavailable — tap TAKE OVER to talk normally.",
                )
            }
            return
        }

        val history = mutableListOf("assistant" to greeting)
        val contactHints = AudioTranscriber.safeContactNameHints(context)
        var silenceTurns = 0

        while (scope.isActive && isSessionStillAiActive(sessionId)) {
            val snapNow = ZaraCallSessionManager.session.value
            var activeLang = snapNow.detectedLanguage

            ZaraCallSessionManager.updateSessionState {
                it.copy(state = CallSessionState.LISTENING, statusNote = "Listening ($voiceLabel)…")
            }
            when (val cap = captureSingleCallerUtterance(context, sessionId)) {
                is CaptureResult.HardwareBlocked -> {
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(
                            state = CallSessionState.AI_PAUSED,
                            audioPathMode = CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED,
                            errorDetails = cap.reason,
                            statusNote = "OS/DSP blocked call audio capture (${cap.reason}). Tap TAKE OVER.",
                        )
                    }
                    break
                }
                is CaptureResult.Silence -> {
                    silenceTurns++
                    if (silenceTurns >= 3) {
                        val closeMsg = if (activeLang.contains("Tamil", true) || activeLang.contains("Tanglish", true)) {
                            "நீங்கள் பேசுவது கேட்கவில்லை. பிறகு அழைக்கவும்."
                        } else {
                            "I could not hear audio on this call path. Please try calling again."
                        }
                        ZaraCallSessionManager.appendTranscriptTurn("zara", closeMsg, activeLang)
                        speakGeminiNativePcm(context, player, apiKey, voiceName, voiceLabel, closeMsg, sessionId)
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(state = CallSessionState.AI_PAUSED, statusNote = "No caller speech detected — tap TAKE OVER or End.")
                        }
                        break
                    }
                }
                is CaptureResult.CapturedPcm -> {
                    silenceTurns = 0
                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.TRANSCRIBING, statusNote = "Transcribing caller speech…")
                    }
                    val transcript = AudioTranscriber.transcribeMultilingualCallSpeech(context, cap.pcm, contactHints)
                    if (!isSessionStillAiActive(sessionId)) break
                    if (transcript.isNullOrBlank()) continue

                    if (config.humanTakeoverShortcutEnabled && ZaraCallPolicyLogic.isOwnerTakeoverPhrase(transcript)) {
                        ZaraCallSessionManager.takeOverCall(context, triggerSource = "voice_command")
                        break
                    }

                    if (config.adaptiveLanguage) {
                        ZaraCallSessionManager.updateSessionState {
                            it.copy(state = CallSessionState.LANGUAGE_DETECTION, statusNote = "Detecting language…")
                        }
                        activeLang = ZaraCallPolicyLogic.detectCallerLanguage(transcript, snapNow.detectedLanguage)
                    }

                    val safeCaller = ZaraCallPolicyLogic.redactSensitiveCallText(transcript)
                    ZaraCallSessionManager.appendTranscriptTurn("caller", safeCaller, activeLang)
                    history += "user" to safeCaller

                    ZaraCallSessionManager.updateSessionState {
                        it.copy(state = CallSessionState.GEMINI_PROCESSING, statusNote = "Gemini thinking ($activeLang)…")
                    }
                    val sysPrompt = ZaraCallPolicyLogic.buildCallSystemPrompt(
                        ownerName = config.ownerPreferredName,
                        approvedNotes = config.approvedOwnerNotes,
                        language = activeLang,
                        purposeHint = ZaraCallSessionManager.session.value.purpose,
                        config = config,
                    )
                    val reply = queryGeminiWithControlledRecovery(context, sessionId, history, sysPrompt)
                        ?: run {
                            ZaraCallSessionManager.updateSessionState {
                                it.copy(
                                    state = CallSessionState.AI_PAUSED,
                                    geminiConnected = false,
                                    statusNote = "Gemini disconnected — tap TAKE OVER to speak normally.",
                                )
                            }
                            break
                        }

                    val endCall = reply.contains(ZaraCallPolicyLogic.END_CALL_TAG)
                    val cleanReply = ZaraCallPolicyLogic.redactSensitiveCallText(
                        reply.replace(ZaraCallPolicyLogic.END_CALL_TAG, "").trim(),
                    )
                    history += "assistant" to cleanReply
                    ZaraCallSessionManager.appendTranscriptTurn("zara", cleanReply, activeLang)
                    val spoke = speakGeminiNativePcm(context, player, apiKey, voiceName, voiceLabel, cleanReply, sessionId)
                    if (!isSessionStillAiActive(sessionId)) break
                    if (endCall && spoke) {
                        delay(350L)
                        ZaraCallSessionManager.endCall()
                        break
                    }
                }
            }
        }
    }

    private suspend fun speakGeminiNativePcm(
        context: Context,
        player: PcmStreamPlayer,
        apiKey: String,
        voiceName: String,
        voiceLabel: String,
        text: String,
        sessionId: String,
    ): Boolean {
        if (!isSessionStillAiActive(sessionId)) return false
        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.GENERATING_SPEECH,
                statusNote = "Generating Gemini Native Audio ($voiceLabel)…",
            )
        }
        val pcm = GeminiVoicePreview.synthesizePcm(context, apiKey, voiceName, text) ?: return false
        if (!isSessionStillAiActive(sessionId)) return false

        val token = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.GEMINI_LIVE) {
            player.interrupt()
        }
        ZaraCallSessionManager.updateSessionState {
            it.copy(
                state = CallSessionState.SPEAKING,
                ttsSpeaking = true,
                currentZaraResponse = text,
                statusNote = "ZARA speaking ($voiceLabel)…",
            )
        }
        return try {
            GeminiVoicePreview.playPcmInterruptible(player, pcm) {
                isSessionStillAiActive(sessionId) && ZaraVoiceArbiter.isCurrent(token)
            }
        } finally {
            ZaraVoiceArbiter.release(token, ZaraVoiceArbiter.Channel.GEMINI_LIVE)
            ZaraCallSessionManager.updateSessionState { it.copy(ttsSpeaking = false) }
        }
    }

    private suspend fun queryGeminiWithControlledRecovery(
        context: Context,
        sessionId: String,
        history: List<Pair<String, String>>,
        systemPrompt: String,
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
                            it.copy(state = CallSessionState.RECONNECTING, geminiConnected = false, statusNote = "Reconnecting Gemini…")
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
        var nonEmptyChunks = 0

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
                        val bytes = pcmBuffer.toByteArray()
                        if (bytes.size >= MicStream.RATE / 4) {
                            finishOnce(CaptureResult.CapturedPcm(bytes))
                        }
                    } else if (pcmBuffer.size() >= MicStream.RATE * 2 * 14) {
                        finishOnce(CaptureResult.CapturedPcm(pcmBuffer.toByteArray()))
                    }
                },
                audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )

            if (!mic.start()) {
                finishOnce(CaptureResult.HardwareBlocked("AudioRecord blocked or busy in MODE_IN_CALL"))
                return@suspendCancellableCoroutine
            }

            timeoutJob = scope.launch {
                delay(11_000L)
                if (!cont.isActive) return@launch
                if (nonEmptyChunks == 0) {
                    finishOnce(CaptureResult.HardwareBlocked("Zero microphone frames during cellular call (OEM/OS capture policy)"))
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

    fun finalizeAndSaveSummary(
        context: Context,
        snap: CallSessionSnapshot,
        cause: DisconnectCause?,
    ) {
        val app = context.applicationContext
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
                snap.aiActiveForCall && snap.transcriptTurns.any { it.speaker == "zara" } -> "Handled by Gemini Live Voice (${config.selectedVoiceId})"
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

    private fun isSessionStillAiActive(sessionId: String): Boolean {
        val snap = ZaraCallSessionManager.session.value
        return activeSessionId == sessionId &&
            snap.callSessionId == sessionId &&
            snap.aiActiveForCall &&
            !snap.humanTakeover &&
            snap.state !in setOf(CallSessionState.IDLE, CallSessionState.HUMAN_TAKEOVER, CallSessionState.AI_PAUSED, CallSessionState.ENDING, CallSessionState.COMPLETED, CallSessionState.FAILED)
    }
}
