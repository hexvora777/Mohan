package com.aura.aura_ui.voice.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.AgentStreamEvent
import com.aura.aura_ui.agent.conversation.LiveModelResolver
import com.aura.aura_ui.agent.conversation.PersonaOwner
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.PcmStreamPlayer
import com.aura.aura_ui.voice.BargeInGate
import com.aura.aura_ui.voice.CommAudio
import com.aura.aura_ui.voice.LiveSessionPhase
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.VoiceIo
import com.aura.aura_ui.zara.VoiceSessionContext
import com.aura.aura_ui.zara.ZaraConfigStore
import com.aura.aura_ui.zara.ZaraVoiceArbiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Authentic Google Gemini Live API client ([VoiceIo]) over `BidiGenerateContent` WebSockets.
 *
 * Implements full end-to-end multimodal streaming:
 * - Resolves supported `bidiGenerateContent` models dynamically via [LiveModelResolver].
 * - Streams 16 kHz mono PCM from [MicStream] (Silero VAD + hardware AEC + [BargeInGate]).
 * - Plays Gemini Live's native 24 kHz mono PCM responses directly via [PcmStreamPlayer] without any
 *   `SAY:` loop or intermediate STT+TTS relay.
 * - Executes ZARA's verified Android actions & `ToolHub` tools via WebSocket `toolCall` /
 *   `toolCallCancellation` / `toolResponse` round-trips through [LiveToolBridge].
 * - Maintains strict single-session & single-mic invariants and surfaces typed [LiveFailure] states
 *   explicitly without silent fallback to [com.aura.aura_ui.voice.local.LocalVoice].
 */
class LiveVoice(
    private val context: Context,
    private val apiKey: String,
    private val voiceName: String,
    private val vocabulary: () -> List<String>,
    private val scope: CoroutineScope,
    private val listener: VoiceIo.Listener,
    private val wsEndpoint: String = LiveWire.ENDPOINT,
    private val modelsBaseUrl: String = "https://generativelanguage.googleapis.com",
    private val httpClient: OkHttpClient = DEFAULT_HTTP_CLIENT,
    private val toolBridge: LiveToolBridge = LiveToolBridge(context),
    private val resolvedModelOverride: LiveModelResolver.LiveModelSpec? = null,
    private val onAgentToolStreamEvent: (AgentStreamEvent) -> Unit = {},
) : VoiceIo {

    companion object {
        const val TAG = "LiveVoice"
        private const val SETUP_TIMEOUT_MS = 12_000L
        private const val MAX_RECONNECT_ATTEMPTS = 2
        private const val PREROLL_CHUNKS = 8
        private const val RECONNECT_BASE_DELAY_MS = 900L

        private val DEFAULT_HTTP_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
        }
    }

    private sealed interface PlaybackMsg {
        class AudioChunk(val gen: Long, val pcm24k: ByteArray) : PlaybackMsg
        class DrainTurn(val gen: Long) : PlaybackMsg
    }

    private val openMutex = Mutex()
    private val sessionGen = AtomicLong(0L)
    private val audioTurnGen = AtomicLong(0L)
    private val socketOrdinal = AtomicInteger(0)

    private var liveScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var playbackChannel = Channel<PlaybackMsg>(Channel.UNLIMITED)
    private var playbackJob: Job? = null

    @Volatile private var ws: WebSocket? = null
    @Volatile private var setupCompleted = false
    @Volatile private var activeModel: LiveModelResolver.LiveModelSpec? = null
    @Volatile private var resumeHandle: String? = null
    @Volatile private var closed = false
    @Volatile private var reconnecting = false
    @Volatile private var reconnectAttempts = 0

    @Volatile private var currentPhase: LiveSessionPhase = LiveSessionPhase.IDLE
    @Volatile override var listening: Boolean = false
        private set
    override val supportsBargeIn: Boolean = true
    @Volatile override var speaking: Boolean = false
        private set

    @Volatile private var mic: MicStream? = null
    @Volatile private var player: PcmStreamPlayer? = null
    @Volatile private var arbiterToken: Long = 0L

    private val bargeInGate = BargeInGate()
    private val preRoll = ArrayDeque<ByteArray>(PREROLL_CHUNKS + 2)
    @Volatile private var inSpeech = false
    @Volatile private var sentSpeechInTurn = false
    @Volatile private var bargeInConfirmedInTurn = false
    @Volatile private var turnAudioStartedAtMs = 0L
    @Volatile private var turnPlaybackStartedAtMs = 0L
    @Volatile private var recentSpeakerRms = 0f

    private val heardPartialBuf = StringBuilder()
    private val heardFinalBuf = StringBuilder()
    private val spokenBuf = StringBuilder()
    @Volatile private var lastUserFinalText: String = ""
    @Volatile private var surfaceThreadId: String = "voice-live"

    private val pendingToolJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var setupSignal: CompletableDeferred<Boolean>? = null
    @Volatile private var lastSetupFailure: LiveFailure? = null

    private fun transitionPhase(phase: LiveSessionPhase, detail: String = "") {
        currentPhase = phase
        listener.onLivePhase(phase, detail)
    }

    override suspend fun open(): Boolean = openMutex.withLock {
        if (closed) {
            closed = false
        }
        if (ws != null && setupCompleted) {
            transitionPhase(LiveSessionPhase.LIVE_ACTIVE, activeModel?.modelName.orEmpty())
            return@withLock true
        }
        if (apiKey.isBlank()) {
            reportFatalFailure(LiveErrorClassifier.noApiKey())
            return@withLock false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            reportFatalFailure(LiveErrorClassifier.micPermissionDenied())
            return@withLock false
        }

        lastSetupFailure = null
        reconnectAttempts = 0
        transitionPhase(LiveSessionPhase.CONNECTING, "resolving_model")

        val modelSpec = resolvedModelOverride ?: when (
            val res = LiveModelResolver.resolveLiveModel(
                apiKey = apiKey,
                preferExtendedThinking = false,
                client = httpClient,
                baseUrl = modelsBaseUrl,
            )
        ) {
            is LiveModelResolver.LiveModelResolution.Success -> res.selected
            is LiveModelResolver.LiveModelResolution.Failure -> {
                reportFatalFailure(res.failure)
                return@withLock false
            }
        }
        activeModel = modelSpec

        surfaceThreadId = runCatching {
            com.aura.aura_ui.agentcore.AgentCore.get(context).ensureSurfaceThreadId()
        }.getOrDefault("voice-live")

        ensureLiveWorkersStarted()
        val ok = openWebSocketLocked(modelSpec, isReconnect = false)
        if (!ok) {
            cleanupSessionResources()
            return@withLock false
        }
        runCatching { CommAudio.enter(context) }
        seedRecentHistoryIfFresh()
        listener.onLiveModelResolved(modelSpec.modelName, modelSpec.displayLabel)
        transitionPhase(LiveSessionPhase.LIVE_ACTIVE, modelSpec.modelName)
        true
    }

    private fun ensureLiveWorkersStarted() {
        if (!liveScope.isActive) {
            liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        if (playbackJob?.isActive != true) {
            playbackChannel.close()
            playbackChannel = Channel(Channel.UNLIMITED)
            playbackJob = liveScope.launch { runPlaybackLoop() }
        }
    }

    private suspend fun openWebSocketLocked(
        modelSpec: LiveModelResolver.LiveModelSpec,
        isReconnect: Boolean,
    ): Boolean {
        val myGen = sessionGen.incrementAndGet()
        val myOrdinal = socketOrdinal.incrementAndGet()
        setupCompleted = false
        lastSetupFailure = null

        val declarations = runCatching { toolBridge.declarations() }.getOrElse { emptyList() }
        val prefersTamil = ZaraConfigStore.prefersTamil(context)
        val ownerName = runCatching { PersonaOwner.get(context) }.getOrNull()
        val sysInstruction = LiveSystemPrompt.build(
            ownerName = ownerName,
            prefersTamil = prefersTamil,
            vocabulary = vocabulary(),
            recentContextSummary = toolBridge.recentContextSummary(),
            deviceSummary = toolBridge.deviceSnapshotSummary(),
        )
        val thinkingLevel = if (modelSpec.supportsThinking && modelSpec.modelName.contains("gemini-4-live", ignoreCase = true)) {
            "low"
        } else {
            null
        }
        val setupPayload = LiveWire.setup(
            LiveWire.Setup(
                voice = voiceName,
                vocabulary = vocabulary(),
                resumeHandle = resumeHandle,
                full = !isReconnect,
                model = modelSpec.modelName,
                systemInstruction = sysInstruction,
                tools = declarations,
                thinkingLevel = thinkingLevel,
                supportsNonBlockingTools = modelSpec.supportsNonBlockingTools,
            ),
        )

        val deferred = CompletableDeferred<Boolean>()
        setupSignal = deferred
        val url = if (wsEndpoint.contains("?")) "$wsEndpoint&key=$apiKey" else "$wsEndpoint?key=$apiKey"
        val request = Request.Builder().url(url).build()

        ws?.cancel()
        val socket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed || sessionGen.get() != myGen) {
                        webSocket.close(1000, "superseded")
                        deferred.complete(false)
                        return
                    }
                    Log.i(TAG, "WebSocket#$myOrdinal opened (${modelSpec.modelName}, resume=${resumeHandle != null})")
                    webSocket.send(setupPayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed || sessionGen.get() != myGen) return
                    handleRawServerMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    if (closed || sessionGen.get() != myGen) return
                    handleRawServerMessage(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (sessionGen.get() != myGen) return
                    Log.w(TAG, "WebSocket#$myOrdinal closing code=$code reason=$reason")
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (closed || sessionGen.get() != myGen) {
                        deferred.complete(false)
                        return
                    }
                    val failure = LiveErrorClassifier.classifyApiError(
                        code = code,
                        status = "WS_$code",
                        message = reason.ifBlank { "WebSocket closed (code $code)" },
                    )
                    if (!deferred.isCompleted) {
                        lastSetupFailure = failure
                        deferred.complete(false)
                    } else if (code != 1000) {
                        handleTransportDrop(failure, isUnexpected = true)
                    } else {
                        transitionPhase(LiveSessionPhase.SESSION_ENDED, "normal_close")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (closed || sessionGen.get() != myGen) {
                        deferred.complete(false)
                        return
                    }
                    val httpCode = response?.code
                    val body = runCatching { response?.body?.string() }.getOrNull()
                    val failure = LiveErrorClassifier.classifyThrowable(t, httpCode, body)
                    Log.w(TAG, "WebSocket#$myOrdinal failure: ${failure.technicalDetail}")
                    if (!deferred.isCompleted) {
                        lastSetupFailure = failure
                        deferred.complete(false)
                    } else {
                        handleTransportDrop(failure, isUnexpected = true)
                    }
                }
            },
        )
        ws = socket

        val ok = withTimeoutOrNull(SETUP_TIMEOUT_MS) { deferred.await() } ?: false
        if (!ok) {
            socket.cancel()
            if (ws === socket) ws = null
            val failure = lastSetupFailure ?: LiveErrorClassifier.classifyThrowable(
                RuntimeException("Gemini Live setup timed out after ${SETUP_TIMEOUT_MS}ms"),
            )
            if (failure.kind == LiveErrorKind.MODEL_UNSUPPORTED) {
                LiveModelResolver.markModelRejected(apiKey, modelSpec.modelName)
            }
            if (!isReconnect) {
                reportFatalFailure(failure)
            }
            return false
        }
        return true
    }

    private fun handleRawServerMessage(raw: String) {
        for (event in LiveWire.parse(raw)) {
            onServerEvent(event)
        }
    }

    private fun onServerEvent(event: LiveEvent) {
        when (event) {
            LiveEvent.SetupComplete -> {
                setupCompleted = true
                reconnectAttempts = 0
                reconnecting = false
                setupSignal?.complete(true)
                listener.onReconnected()
                if (listening) {
                    transitionPhase(LiveSessionPhase.LIVE_ACTIVE, "setup_complete")
                }
            }

            is LiveEvent.ApiError -> {
                val failure = LiveErrorClassifier.classifyApiError(event.code, event.status, event.message)
                Log.e(TAG, "Gemini Live API error: ${failure.technicalDetail}")
                if (failure.kind == LiveErrorKind.MODEL_UNSUPPORTED) {
                    activeModel?.modelName?.let { LiveModelResolver.markModelRejected(apiKey, it) }
                }
                lastSetupFailure = failure
                if (setupSignal?.isCompleted == false) {
                    setupSignal?.complete(false)
                } else if (!failure.retryable ||
                    failure.kind == LiveErrorKind.AUTH_FAILED ||
                    failure.kind == LiveErrorKind.QUOTA_EXHAUSTED ||
                    failure.kind == LiveErrorKind.MODEL_UNSUPPORTED
                ) {
                    reportFatalFailure(failure)
                    closeInternal(emitEnded = false)
                } else {
                    handleTransportDrop(failure, isUnexpected = true)
                }
            }

            is LiveEvent.Audio -> {
                handleIncomingAssistantAudio(event.pcm24k)
            }

            is LiveEvent.HeardPartial -> {
                if (canAcceptUserTranscript()) {
                    heardPartialBuf.append(event.text)
                    val combined = heardPartialBuf.toString().trim()
                    if (combined.isNotEmpty()) {
                        listener.onHearing(combined)
                    }
                }
            }

            is LiveEvent.Heard -> {
                if (canAcceptUserTranscript()) {
                    heardFinalBuf.append(event.text)
                    val combined = heardFinalBuf.toString().trim()
                    if (combined.isNotEmpty()) {
                        listener.onHearing(combined)
                        if (event.finished) {
                            commitUserTranscriptLocked(combined)
                        }
                    }
                }
            }

            is LiveEvent.Spoken -> {
                spokenBuf.append(event.text)
                val full = spokenBuf.toString().trim()
                if (full.isNotEmpty()) {
                    listener.onSpeaking(full)
                    listener.onSpeakingProgress()
                }
            }

            is LiveEvent.ToolCalls -> {
                handleToolCalls(event.calls)
            }

            is LiveEvent.ToolCallCancellation -> {
                event.ids.forEach { id ->
                    pendingToolJobs.remove(id)?.cancel(CancellationException("Gemini Live toolCallCancellation"))
                }
            }

            LiveEvent.Interrupted -> {
                handleServerOrLocalInterruption(fromServer = true, reason = "server_interrupted")
            }

            LiveEvent.GenerationComplete -> {
                // Generation finished producing tokens; TurnComplete triggers playback drain completion.
                flushPendingUserTranscriptIfNeeded()
            }

            LiveEvent.TurnComplete -> {
                flushPendingUserTranscriptIfNeeded()
                val gen = audioTurnGen.get()
                if (speaking) {
                    playbackChannel.trySend(PlaybackMsg.DrainTurn(gen))
                } else {
                    finalizeAssistantTurn(completed = true, reason = "live_text_only_turn")
                }
            }

            is LiveEvent.UserActivity -> {
                if (event.started) {
                    if (!speaking) {
                        transitionPhase(LiveSessionPhase.USER_SPEAKING, "server_vad_start")
                    }
                    listener.onUserSpeech(true)
                } else {
                    listener.onUserSpeech(false)
                }
            }

            is LiveEvent.InteractionStatus -> {
                Log.d(TAG, "Gemini Live interactionStatus=${event.status}")
            }

            is LiveEvent.Resumption -> {
                if (event.resumable && !event.handle.isNullOrBlank()) {
                    resumeHandle = event.handle
                }
            }

            is LiveEvent.GoAway -> {
                schedulePreemptiveRefresh()
            }

            is LiveEvent.Usage -> Unit
            is LiveEvent.Unknown -> Log.d(TAG, "Unparsed frame: ${event.raw}")
        }
    }

    private fun canAcceptUserTranscript(): Boolean =
        listening && (!speaking || bargeInConfirmedInTurn)

    private fun flushPendingUserTranscriptIfNeeded() {
        val pending = heardFinalBuf.toString().trim()
            .ifBlank { heardPartialBuf.toString().trim() }
        if (pending.isNotBlank() && pending != lastUserFinalText) {
            commitUserTranscriptLocked(pending)
        }
    }

    private fun commitUserTranscriptLocked(text: String) {
        heardPartialBuf.clear()
        heardFinalBuf.clear()
        lastUserFinalText = text
        listener.onLiveUserTranscriptFinal(text)
    }

    private fun handleIncomingAssistantAudio(pcm24k: ByteArray) {
        if (pcm24k.isEmpty() || closed) return
        val wasSpeaking = speaking
        if (!wasSpeaking) {
            val now = System.currentTimeMillis()
            val gen = audioTurnGen.incrementAndGet()
            bargeInConfirmedInTurn = false
            bargeInGate.reset()
            turnAudioStartedAtMs = now
            turnPlaybackStartedAtMs = now
            spokenBuf.clear()
            speaking = true
            arbiterToken = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.GEMINI_LIVE) {
                stopSpeaking()
            }
            transitionPhase(LiveSessionPhase.GEMINI_SPEAKING, "native_audio_start")
            Log.d(TAG, "Started native Gemini audio playback turn gen=$gen")
        }
        listener.onSpeakingProgress()
        playbackChannel.trySend(PlaybackMsg.AudioChunk(audioTurnGen.get(), pcm24k))
    }

    private suspend fun runPlaybackLoop() {
        for (msg in playbackChannel) {
            if (closed) break
            when (msg) {
                is PlaybackMsg.AudioChunk -> {
                    if (msg.gen != audioTurnGen.get()) continue
                    val trackPlayer = ensurePlayerStarted()
                    if (trackPlayer == null) {
                        reportFatalFailure(LiveErrorClassifier.audioInitFailed("AudioTrack initialization failed"))
                        stopSpeaking()
                        continue
                    }
                    recentSpeakerRms = computePcm16Rms(msg.pcm24k)
                    if (msg.gen == audioTurnGen.get()) {
                        trackPlayer.writeChunk(msg.pcm24k)
                        if (turnPlaybackStartedAtMs == 0L) {
                            turnPlaybackStartedAtMs = System.currentTimeMillis()
                        }
                        listener.onLevel((recentSpeakerRms * 2.5f).coerceIn(0f, 1f))
                    }
                }

                is PlaybackMsg.DrainTurn -> {
                    if (msg.gen != audioTurnGen.get()) continue
                    val activePlayer = player
                    if (activePlayer != null && activePlayer.isPlaying) {
                        val deadline = System.currentTimeMillis() + (activePlayer.remainingPlaybackMs() + 260L).coerceIn(120L, 4_500L)
                        while (!closed && msg.gen == audioTurnGen.get() && activePlayer.remainingPlaybackMs() > 16L && System.currentTimeMillis() < deadline) {
                            delay(40L)
                        }
                    }
                    if (!closed && msg.gen == audioTurnGen.get()) {
                        recentSpeakerRms = 0f
                        listener.onLevel(0f)
                        finalizeAssistantTurn(completed = true, reason = "live_natural_completion")
                    }
                }
            }
        }
    }

    private fun ensurePlayerStarted(): PcmStreamPlayer? {
        val existing = player
        if (existing != null && existing.isPlaying) return existing
        val created = existing ?: PcmStreamPlayer().also { player = it }
        return if (created.start()) created else null
    }

    private fun finalizeAssistantTurn(completed: Boolean, reason: String) {
        val text = spokenBuf.toString().trim()
        spokenBuf.clear()
        speaking = false
        turnAudioStartedAtMs = 0L
        turnPlaybackStartedAtMs = 0L
        recentSpeakerRms = 0f
        bargeInGate.reset()
        ZaraVoiceArbiter.release(arbiterToken, ZaraVoiceArbiter.Channel.GEMINI_LIVE)
        if (!closed) {
            listener.onLiveAssistantTurnCompleted(text, completed)
            listener.onSpokenWithReason(completed, reason)
            val nextPhase = when {
                pendingToolJobs.isNotEmpty() -> LiveSessionPhase.TOOL_EXECUTING
                inSpeech -> LiveSessionPhase.USER_SPEAKING
                listening -> LiveSessionPhase.LIVE_ACTIVE
                else -> currentPhase
            }
            if (currentPhase != LiveSessionPhase.ERROR && currentPhase != LiveSessionPhase.SESSION_ENDED) {
                transitionPhase(nextPhase, reason)
            }
        }
    }

    private fun handleServerOrLocalInterruption(fromServer: Boolean, reason: String) {
        if (!speaking) {
            if (fromServer) listener.onBargeInEvaluated(false, "ignored_not_speaking")
            return
        }
        audioTurnGen.incrementAndGet()
        player?.interrupt()
        recentSpeakerRms = 0f
        bargeInConfirmedInTurn = true
        listener.onBargeInEvaluated(true, reason)
        transitionPhase(LiveSessionPhase.INTERRUPTED, reason)
        finalizeAssistantTurn(completed = false, reason = reason)
        if (listening && inSpeech) {
            transitionPhase(LiveSessionPhase.USER_SPEAKING, "resumed_user_after_barge_in")
        }
    }

    private fun handleToolCalls(calls: List<LiveWire.LiveFunctionCall>) {
        if (calls.isEmpty() || closed) return
        val specSupportsNonBlocking = activeModel?.supportsNonBlockingTools == true
        transitionPhase(LiveSessionPhase.TOOL_EXECUTING, calls.joinToString(",") { it.name })

        calls.forEach { call ->
            val job = liveScope.launch {
                val argsPreview = call.args.toString().take(120)
                listener.onLiveToolEvent(call.name, running = true, ok = true, summary = argsPreview)
                try {
                    val utteranceSnapshot = lastUserFinalText.ifBlank { heardPartialBuf.toString().trim() }
                    val res = toolBridge.execute(
                        name = call.name,
                        args = call.args,
                        lastUserUtterance = utteranceSnapshot,
                        threadId = surfaceThreadId,
                        onStreamEvent = onAgentToolStreamEvent,
                    )
                    listener.onLiveToolEvent(call.name, running = false, ok = res.ok, summary = res.outputText)
                    val scheduling = if (specSupportsNonBlocking) LiveWire.SCHEDULING_WHEN_IDLE else null
                    val responseFrame = LiveWire.toolResponse(
                        listOf(
                            LiveWire.LiveFunctionResponse(
                                id = call.id,
                                name = call.name,
                                response = res.payloadJson,
                                scheduling = scheduling,
                            ),
                        ),
                    )
                    if (!closed && setupCompleted) {
                        val sent = ws?.send(responseFrame) == true
                        if (!sent) {
                            Log.w(TAG, "Failed sending toolResponse for ${call.name} (${call.id})")
                        }
                    }
                } catch (ce: CancellationException) {
                    Log.i(TAG, "Tool call cancelled: ${call.name} (${call.id})")
                    listener.onLiveToolEvent(call.name, running = false, ok = false, summary = "Cancelled")
                } finally {
                    pendingToolJobs.remove(call.id)
                }
            }
            pendingToolJobs[call.id] = job
        }
    }

    override fun listen(on: Boolean) {
        if (closed) return
        if (on) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                reportFatalFailure(LiveErrorClassifier.micPermissionDenied())
                return
            }
            if (listening && mic != null) return
            listening = true
            inSpeech = false
            sentSpeechInTurn = false
            bargeInConfirmedInTurn = false
            preRoll.clear()
            heardPartialBuf.clear()
            heardFinalBuf.clear()
            val captured = mic ?: MicStream(
                context = context,
                scope = scope,
                onChunk = ::onMicChunk,
                audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            ).also { mic = it }

            val started = captured.start()
            if (!started) {
                listening = false
                mic = null
                reportFatalFailure(LiveErrorClassifier.audioInitFailed("AudioRecord start failed"))
                return
            }
            if (!speaking && setupCompleted) {
                transitionPhase(LiveSessionPhase.LIVE_ACTIVE, "mic_open")
            }
        } else {
            listening = false
            inSpeech = false
            preRoll.clear()
            if (sentSpeechInTurn && setupCompleted) {
                ws?.send(LiveWire.audioStreamEnd())
                sentSpeechInTurn = false
            }
            mic?.stop()
            mic = null
            listener.onLevel(0f)
            if (!speaking && setupCompleted && currentPhase != LiveSessionPhase.TOOL_EXECUTING) {
                transitionPhase(LiveSessionPhase.IDLE, "mic_closed")
            }
        }
    }

    private fun onMicChunk(pcm16k: ByteArray, events: List<SpeechEvent>, level: Float) {
        if (closed || !listening) return
        if (!speaking) listener.onLevel(level)

        val vadActive = inSpeech || events.any { it is SpeechEvent.SpeechStart }
        if (speaking && !bargeInConfirmedInTurn) {
            val micRms = computePcm16Rms(pcm16k)
            val decision = bargeInGate.evaluate(
                nowMs = System.currentTimeMillis(),
                isSpeaking = true,
                sayStartedAtMs = turnAudioStartedAtMs,
                playbackStartedAtMs = turnPlaybackStartedAtMs,
                vadSpeechActive = vadActive,
                micRms = micRms,
                recentSpeakerRms = recentSpeakerRms,
            )
            if (!decision.confirmed) {
                if (decision.reason == "holding_within_grace" || decision.reason == "sustaining_candidate") {
                    bufferPreroll(pcm16k)
                } else {
                    preRoll.clear()
                }
                return
            }
            handleServerOrLocalInterruption(fromServer = false, reason = decision.reason)
            inSpeech = true
            sentSpeechInTurn = true
            flushPrerollAndChunk(pcm16k)
            return
        }

        if (events.any { it is SpeechEvent.SpeechStart }) {
            inSpeech = true
            sentSpeechInTurn = true
            heardPartialBuf.clear()
            heardFinalBuf.clear()
            transitionPhase(LiveSessionPhase.USER_SPEAKING, "local_vad_start")
            listener.onUserSpeech(true)
            flushPrerollAndChunk(pcm16k)
            return
        }

        if (inSpeech) {
            sendAudioChunk(pcm16k)
            if (events.any { it is SpeechEvent.SpeechEnd }) {
                inSpeech = false
                if (sentSpeechInTurn && setupCompleted) {
                    ws?.send(LiveWire.audioStreamEnd())
                    sentSpeechInTurn = false
                }
                listener.onUserSpeech(false)
                if (!speaking && setupCompleted && pendingToolJobs.isEmpty()) {
                    transitionPhase(LiveSessionPhase.LIVE_ACTIVE, "local_vad_end")
                }
            }
        } else {
            bufferPreroll(pcm16k)
        }
    }

    private fun bufferPreroll(pcm: ByteArray) {
        if (preRoll.size >= PREROLL_CHUNKS) preRoll.removeFirst()
        preRoll.addLast(pcm)
    }

    private fun flushPrerollAndChunk(current: ByteArray) {
        while (preRoll.isNotEmpty()) {
            sendAudioChunk(preRoll.removeFirst())
        }
        sendAudioChunk(current)
    }

    private fun sendAudioChunk(pcm16k: ByteArray) {
        if (!setupCompleted || closed) return
        val b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
        ws?.send(LiveWire.audio(b64))
    }

    override fun sendUserText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || closed || !setupCompleted) return
        lastUserFinalText = clean
        ws?.send(LiveWire.textTurn(clean, turnComplete = true))
    }

    private fun seedRecentHistoryIfFresh() {
        if (!resumeHandle.isNullOrBlank()) return
        val recent = VoiceSessionContext.shared.snapshot().recentTurns.takeLast(6)
        if (recent.isEmpty()) return
        LiveWire.historySeed(recent.map { it.role to it.text })?.let { seed ->
            ws?.send(seed)
        }
    }

    /**
     * Explicit notification/prompt delivery only when the host explicitly calls [say] (never used
     * for conversational user turns). Routes through Gemini Live cleanly without any `SAY:` loop.
     */
    override fun say(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || closed) {
            listener.onSpokenWithReason(true, "empty_say")
            return
        }
        if (setupCompleted) {
            ws?.send(
                LiveWire.textTurn(
                    "[System notification for user — convey naturally in one short sentence matching their language]: $clean",
                    turnComplete = true,
                ),
            )
        }
    }

    override fun stopSpeaking() {
        if (!speaking) return
        audioTurnGen.incrementAndGet()
        player?.interrupt()
        recentSpeakerRms = 0f
        finalizeAssistantTurn(completed = false, reason = "explicit_stop_speaking")
    }

    private fun handleTransportDrop(failure: LiveFailure, isUnexpected: Boolean) {
        if (closed || reconnecting) return
        if (!failure.retryable || reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            reportFatalFailure(failure)
            closeInternal(emitEnded = false)
            return
        }
        reconnecting = true
        reconnectAttempts++
        transitionPhase(LiveSessionPhase.RECONNECTING, "drop_attempt_$reconnectAttempts")
        listener.onReconnecting("gemini_live_reconnect_$reconnectAttempts")

        liveScope.launch {
            delay(RECONNECT_BASE_DELAY_MS * reconnectAttempts)
            if (closed) return@launch
            openMutex.withLock {
                if (closed) return@withLock
                val model = resolvedModelOverride ?: when (
                    val res = LiveModelResolver.resolveLiveModel(
                        apiKey = apiKey,
                        client = httpClient,
                        baseUrl = modelsBaseUrl,
                    )
                ) {
                    is LiveModelResolver.LiveModelResolution.Success -> res.selected
                    is LiveModelResolver.LiveModelResolution.Failure -> {
                        reconnecting = false
                        reportFatalFailure(res.failure)
                        closeInternal(emitEnded = false)
                        return@withLock
                    }
                }
                activeModel = model
                val ok = openWebSocketLocked(model, isReconnect = true)
                reconnecting = false
                if (ok) {
                    transitionPhase(
                        if (inSpeech) LiveSessionPhase.USER_SPEAKING else LiveSessionPhase.LIVE_ACTIVE,
                        "reconnected",
                    )
                } else {
                    reportFatalFailure(lastSetupFailure ?: failure)
                    closeInternal(emitEnded = false)
                }
            }
        }
    }

    private fun schedulePreemptiveRefresh() {
        if (closed || reconnecting || resumeHandle.isNullOrBlank()) return
        reconnecting = true
        transitionPhase(LiveSessionPhase.RECONNECTING, "goaway_refresh")
        listener.onReconnecting("gemini_live_goaway_refresh")
        liveScope.launch {
            openMutex.withLock {
                if (closed) return@withLock
                val model = activeModel ?: return@withLock
                val ok = openWebSocketLocked(model, isReconnect = true)
                reconnecting = false
                if (ok) {
                    transitionPhase(LiveSessionPhase.LIVE_ACTIVE, "goaway_refreshed")
                } else {
                    reportFatalFailure(
                        lastSetupFailure ?: LiveErrorClassifier.classifyApiError(
                            code = null,
                            status = "SESSION_EXPIRED",
                            message = "Session expired during GoAway handover",
                        ),
                    )
                }
            }
        }
    }

    private fun reportFatalFailure(failure: LiveFailure) {
        val tamil = ZaraConfigStore.prefersTamil(context)
        transitionPhase(LiveSessionPhase.ERROR, failure.technicalDetail)
        listener.onLiveFailure(failure)
        listener.onTrouble(failure.localizedMessage(tamil))
    }

    override fun close() {
        closeInternal(emitEnded = true)
    }

    private fun closeInternal(emitEnded: Boolean) {
        if (closed && ws == null && mic == null && player == null) return
        closed = true
        sessionGen.incrementAndGet()
        audioTurnGen.incrementAndGet()
        listening = false
        speaking = false
        setupCompleted = false
        setupSignal?.complete(false)
        pendingToolJobs.values.forEach { it.cancel() }
        pendingToolJobs.clear()
        cleanupSessionResources()
        if (emitEnded) {
            transitionPhase(LiveSessionPhase.SESSION_ENDED, "closed")
            transitionPhase(LiveSessionPhase.IDLE, "idle")
        }
    }

    private fun cleanupSessionResources() {
        runCatching { ws?.close(1000, "bye") }
        ws = null
        runCatching { mic?.stop() }
        mic = null
        runCatching { player?.stop() }
        player = null
        playbackJob?.cancel()
        playbackJob = null
        playbackChannel.close()
        liveScope.cancel()
        ZaraVoiceArbiter.release(arbiterToken, ZaraVoiceArbiter.Channel.GEMINI_LIVE)
        runCatching { CommAudio.leave(context) }
        recentSpeakerRms = 0f
        listener.onLevel(0f)
    }

    private fun computePcm16Rms(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0f
        val samples = pcm.size / 2
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        for (i in 0 until samples) {
            val s = bb.short / 32768.0
            sumSq += s * s
        }
        return sqrt(sumSq / samples).toFloat()
    }
}
