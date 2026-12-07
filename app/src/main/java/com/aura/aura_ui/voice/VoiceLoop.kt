package com.aura.aura_ui.voice

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.research.TaskResearch
import com.aura.aura_ui.agent.conversation.CompanionConfig
import com.aura.aura_ui.services.AgentStatusRegistry
import com.aura.aura_ui.services.ControlLockStore
import com.aura.aura_ui.voice.live.LiveErrorClassifier
import com.aura.aura_ui.voice.live.LiveFailure
import com.aura.aura_ui.voice.live.LiveVoice
import com.aura.aura_ui.voice.local.LocalVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One voice conversation: the glue between AURA's ears and mouth ([VoiceIo]) and its brain
 * (AgentCore, reached through [Brain]). Plain code, no model: it opens and closes the mic, hands
 * each finished utterance to the brain, and speaks what the brain answers.
 *
 * - Contract: [start] opens the voice the user chose (Gemini 3.8 Live with a saved Gemini key and
 *   Live switched on, else Moonshine + Piper) and greets only when asked to, which the overlay does
 *   for the AURA button and the wake word. A task typed as text never starts a conversation.
 *   After a reply the mic follows [After]: a short follow-up window for an answer, closed after a
 *   task. While the mic is open, touching the screen never pauses AURA (it is the person talking to
 *   it). The conversation ends itself after [IDLE_END_MS] with the mic closed.
 * - Fails: a voice that cannot open reports through [trouble] and leaves [phase] OFF.
 * - Change together: `AuraOverlayService` (the only owner) and the overlay's listening bar, which
 *   draws [phase], [level] and [hearing].
 */
class VoiceLoop(
    private val context: Context,
    private val scope: CoroutineScope,
    private val brain: Brain,
    private val liveCallbacks: LiveTurnCallbacks? = null,
) {
    /** Where finished utterances go for LocalVoice. The overlay routes them: an answer, a change to the running task, or a new task. */
    fun interface Brain {
        fun onHeard(text: String)
    }

    /** Native Gemini Live synchronization hooks (transcripts, streaming replies, tool steps, errors). */
    interface LiveTurnCallbacks {
        fun onUserTranscriptFinal(transcript: String) {}
        fun onAssistantSpeechPartial(fullText: String) {}
        fun onAssistantTurnCompleted(transcript: String, completed: Boolean) {}
        fun onToolEvent(toolName: String, running: Boolean, ok: Boolean, summary: String) {}
        fun onModelResolved(modelName: String, displayLabel: String) {}
        fun onLiveFailure(failure: LiveFailure) {}
    }

    enum class Phase { OFF, CONNECTING, LISTENING, THINKING, SPEAKING, IDLE }

    /** Granular 12-state voice lifecycle for deterministic tracing & UI synchronization. */
    enum class VoiceSessionState {
        IDLE,
        WAKE_DETECTED,
        LISTENING,
        PROCESSING,
        GEMINI_REASONING,
        PLANNING,
        EXECUTING,
        VERIFYING,
        SPEAKING,
        INTERRUPTED,
        RECONNECTING,
        ERROR,
    }

    /** What the mic does once AURA has finished saying something. */
    enum class After {
        /** A short window for a follow-up, then closed. */
        FOLLOW_UP,

        /** AURA asked a question: listen for the answer. */
        ANSWER,

        /** A task finished: stay quiet until the wake word, the AURA button or typing. */
        CLOSE,

        /** Hand off cleanly to an active Phone Call / Dialer without holding mic focus. */
        CALL_HANDOFF,
    }

    private val _phase = MutableStateFlow(Phase.OFF)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _sessionState = MutableStateFlow(VoiceSessionState.IDLE)
    val sessionState: StateFlow<VoiceSessionState> = _sessionState.asStateFlow()

    @Volatile private var sessionId: String = java.util.UUID.randomUUID().toString()
    private val turnCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val speakingGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastBargeInDecision: String = ""
    @Volatile private var lastVadResult: String = ""
    @Volatile private var queuedReplyBeforeOpen: Pair<String, After>? = null
    private val queuedStreamChunksBeforeOpen = mutableListOf<Pair<String, Boolean>>()
    @Volatile private var queuedStreamFinishBeforeOpen: Pair<String, After>? = null
    @Volatile private var queuedStreamFinishRequested: Boolean = false

    private fun defaultSessionStateFor(phase: Phase): VoiceSessionState = when (phase) {
        Phase.OFF, Phase.IDLE -> VoiceSessionState.IDLE
        Phase.CONNECTING -> VoiceSessionState.RECONNECTING
        Phase.LISTENING -> VoiceSessionState.LISTENING
        Phase.THINKING -> VoiceSessionState.GEMINI_REASONING
        Phase.SPEAKING -> VoiceSessionState.SPEAKING
    }

    /** Advance granular reasoning/execution lifecycle stage during an active Gemini turn. */
    fun updateExecutionStage(stage: VoiceSessionState, reason: String) {
        if (stage !in setOf(
                VoiceSessionState.GEMINI_REASONING,
                VoiceSessionState.PLANNING,
                VoiceSessionState.EXECUTING,
                VoiceSessionState.VERIFYING,
                VoiceSessionState.ERROR,
            )
        ) {
            return
        }
        val prev = _sessionState.value
        if (prev == stage) return
        _sessionState.value = stage
        com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
            context = context,
            event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                sessionId = sessionId,
                turnSeq = turnCounter.get(),
                previousState = prev.name,
                currentState = stage.name,
                reason = reason,
                micStatus = if (io?.listening == true) "open" else "closed",
                vadResult = lastVadResult,
            ),
        )
    }

    private fun setPhase(
        newPhase: Phase,
        detail: String? = null,
        reason: String = "transition",
        sessionStateOverride: VoiceSessionState? = null,
        echoDetected: Boolean = false,
        unexpectedExit: Boolean = false,
    ) {
        val prevPhase = _phase.value
        val prevSessionState = _sessionState.value
        val mappedSessionState = sessionStateOverride ?: defaultSessionStateFor(newPhase)
        _phase.value = newPhase
        _sessionState.value = mappedSessionState

        val isUnexpectedSpeakingExit = unexpectedExit || (
            prevPhase == Phase.SPEAKING &&
                newPhase == Phase.LISTENING &&
                reason !in setOf(
                    "natural_completion",
                    "live_natural_completion",
                    "tts_natural_completion",
                    "tts_stream_natural_completion",
                    "piper_completed",
                    "empty_stream_finish",
                    "confirmed_barge_in",
                    "manual_mic_tap",
                    "after_follow_up",
                    "after_answer",
                )
            )

        com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
            context = context,
            event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                sessionId = sessionId,
                turnSeq = turnCounter.get(),
                previousState = prevSessionState.name,
                currentState = mappedSessionState.name,
                reason = reason,
                micStatus = if (io?.listening == true) "open" else "closed",
                vadResult = lastVadResult,
                echoDetected = echoDetected,
                bargeInDecision = lastBargeInDecision,
                ttsStatus = com.aura.aura_ui.zara.ZaraDiagnosticTracer.snapshotAudioCapture().ttsStatus,
                unexpectedExit = isUnexpectedSpeakingExit,
            ),
        )

        when (newPhase) {
            Phase.CONNECTING,
            Phase.LISTENING,
            -> com.aura.aura_ui.island.OriginIslandController.startListening(context, detail)
            Phase.THINKING -> com.aura.aura_ui.island.OriginIslandController.startThinking(context, detail)
            Phase.SPEAKING -> com.aura.aura_ui.island.OriginIslandController.startSpeaking(context, detail)
            Phase.IDLE,
            Phase.OFF,
            -> com.aura.aura_ui.island.OriginIslandController.setStandby(context)
        }
    }

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _hearing = MutableStateFlow("")
    val hearing: StateFlow<String> = _hearing.asStateFlow()

    private val _trouble = MutableStateFlow<String?>(null)
    val trouble: StateFlow<String?> = _trouble.asStateFlow()

    private val _livePhase = MutableStateFlow(LiveSessionPhase.IDLE)
    val livePhase: StateFlow<LiveSessionPhase> = _livePhase.asStateFlow()

    private val _liveFailure = MutableStateFlow<LiveFailure?>(null)
    val liveFailure: StateFlow<LiveFailure?> = _liveFailure.asStateFlow()

    private val _liveModelLabel = MutableStateFlow<String?>(null)
    val liveModelLabel: StateFlow<String?> = _liveModelLabel.asStateFlow()

    private var io: VoiceIo? = null
    private var after = After.FOLLOW_UP
    private var windowJob: Job? = null
    private var idleJob: Job? = null
    private var opening: Job? = null
    private var listenPrepJob: Job? = null
    private var thinkingWatchdogJob: Job? = null
    private var speakingWatchdogJob: Job? = null
    @Volatile private var agentRunActive: Boolean = false
    private val standbyWake by lazy { StandbyWakeListener(context, scope) }
    @Volatile private var lastSpokenText: String = ""
    @Volatile private var lastSpokenAtMs: Long = 0L
    @Volatile private var userSpeakingNow = false
    @Volatile private var lastVoiceActivityAtMs: Long = 0L
    private val audioManager by lazy { context.getSystemService(android.media.AudioManager::class.java) }
    private var voiceAudioFocusRequest: android.media.AudioFocusRequest? = null

    private fun requestTransientVoiceFocus() {
        val am = audioManager ?: return
        runCatching {
            val focusListener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
                if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
                    change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    scope.launch {
                        if (_phase.value == Phase.SPEAKING) stopSpeaking()
                        if (change == android.media.AudioManager.AUDIOFOCUS_LOSS) {
                            quiet(keepStandbyWake = false)
                        }
                    }
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                if (voiceAudioFocusRequest == null) {
                    voiceAudioFocusRequest = android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                    ).setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).setOnAudioFocusChangeListener(focusListener).build()
                }
                voiceAudioFocusRequest?.let { am.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    private fun abandonVoiceFocus() {
        val am = audioManager ?: return
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                voiceAudioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    /** Called by orchestrator when an AgentCore automation run begins/ends so THINKING watchdog extends cleanly. */
    fun setExternalRunActive(running: Boolean) {
        agentRunActive = running
        if (!running && _phase.value == Phase.THINKING) {
            armThinkingWatchdog()
        } else if (running && _phase.value == Phase.THINKING) {
            armThinkingWatchdog()
        }
    }

    private fun armThinkingWatchdog() {
        thinkingWatchdogJob?.cancel()
        val timeout = if (agentRunActive) AGENT_THINKING_WATCHDOG_MS else THINKING_WATCHDOG_MS
        thinkingWatchdogJob = scope.launch {
            delay(timeout)
            if (_phase.value == Phase.THINKING && io != null) {
                agentRunActive = false
                Log.w(TAG, "Thinking watchdog fired after ${timeout}ms — recovering cleanly to LISTENING")
                _trouble.value = "Request timed out — I'm listening again."
                listen(reason = "thinking_watchdog_timeout")
            }
        }
    }

    private fun armSpeakingWatchdog() {
        speakingWatchdogJob?.cancel()
        val capturedGen = speakingGeneration.get()
        speakingWatchdogJob = scope.launch {
            delay(SPEAKING_WATCHDOG_MS)
            if (_phase.value == Phase.SPEAKING && io != null && capturedGen == speakingGeneration.get()) {
                Log.w(TAG, "Speaking stall watchdog fired after ${SPEAKING_WATCHDOG_MS}ms without playback progress — recovering cleanly")
                io?.stopSpeaking()
                applyAfter(after, reason = "speaking_watchdog_recovery")
            }
        }
    }

    /** True from [start] until [end]. */
    val active: Boolean get() = io != null || opening?.isActive == true

    val isIdle: Boolean get() = _phase.value == Phase.IDLE
    val isSpeaking: Boolean get() = _phase.value == Phase.SPEAKING
    val isListening: Boolean get() = _phase.value == Phase.LISTENING

    val usesLive: Boolean get() = io is LiveVoice

    val willUseLive: Boolean
        get() = io is LiveVoice || (opening?.isActive == true && CompanionConfig(context).let { it.useGeminiLive && !it.byokKey().isNullOrBlank() })

    private val listener: VoiceIo.Listener = object : VoiceIo.Listener {
        override fun onUserSpeech(started: Boolean) {
            userSpeakingNow = started
            lastVadResult = if (started) "speech_start" else "speech_end"
            lastVoiceActivityAtMs = System.currentTimeMillis()
            if (started) {
                windowJob?.cancel()
                idleJob?.cancel()
                if (_phase.value != Phase.SPEAKING && _phase.value != Phase.LISTENING) {
                    setPhase(Phase.LISTENING, reason = "vad_user_speech_start")
                }
            }
        }

        override fun onHearing(partial: String) {
            _hearing.value = partial
            if (partial.isNotBlank()) {
                lastVoiceActivityAtMs = System.currentTimeMillis()
                if (partial != "…") AgentStatusRegistry.setHeard(partial)
            }
        }

        override fun onHeard(text: String) {
            scope.launch { heard(text) }
        }

        override fun onSpeaking(words: String) {
            AgentStatusRegistry.setSpoken(words)
            if (io is LiveVoice && words.isNotBlank()) {
                scope.launch { liveCallbacks?.onAssistantSpeechPartial(words) }
            }
        }

        override fun onSpeakingProgress() {
            if (_phase.value == Phase.SPEAKING) {
                scope.launch { armSpeakingWatchdog() }
            }
        }

        override fun onLiveModelResolved(modelName: String, displayLabel: String) {
            _liveModelLabel.value = displayLabel
            scope.launch { liveCallbacks?.onModelResolved(modelName, displayLabel) }
        }

        override fun onLiveUserTranscriptFinal(transcript: String) {
            val clean = transcript.trim()
            if (clean.isEmpty()) return
            turnCounter.incrementAndGet()
            _hearing.value = ""
            AgentStatusRegistry.setHeard(clean)
            scope.launch { liveCallbacks?.onUserTranscriptFinal(clean) }
        }

        override fun onLiveAssistantTurnCompleted(transcript: String, completed: Boolean) {
            thinkingWatchdogJob?.cancel()
            agentRunActive = false
            lastSpokenAtMs = System.currentTimeMillis()
            if (transcript.isNotBlank()) {
                lastSpokenText = transcript
                AgentStatusRegistry.setSpoken(transcript)
            }
            scope.launch { liveCallbacks?.onAssistantTurnCompleted(transcript, completed) }
        }

        override fun onLiveToolEvent(toolName: String, running: Boolean, ok: Boolean, summary: String) {
            agentRunActive = running
            if (running) {
                updateExecutionStage(VoiceSessionState.EXECUTING, "live_tool:$toolName")
                scope.launch { armThinkingWatchdog() }
            } else {
                updateExecutionStage(
                    if (ok) VoiceSessionState.VERIFYING else VoiceSessionState.ERROR,
                    "live_tool_done:$toolName",
                )
            }
            scope.launch { liveCallbacks?.onToolEvent(toolName, running, ok, summary) }
        }

        override fun onLivePhase(phase: LiveSessionPhase, detail: String) {
            _livePhase.value = phase
            scope.launch {
                when (phase) {
                    LiveSessionPhase.IDLE -> {
                        if (io == null) {
                            setPhase(Phase.OFF, reason = detail.ifBlank { "live_idle" }, sessionStateOverride = VoiceSessionState.IDLE)
                        } else {
                            setPhase(Phase.IDLE, reason = detail.ifBlank { "live_idle" })
                        }
                    }
                    LiveSessionPhase.WAKE_WORD_DETECTED -> {
                        _sessionState.value = VoiceSessionState.WAKE_DETECTED
                    }
                    LiveSessionPhase.CONNECTING -> {
                        setPhase(Phase.CONNECTING, reason = detail.ifBlank { "live_connecting" }, sessionStateOverride = VoiceSessionState.RECONNECTING)
                    }
                    LiveSessionPhase.LIVE_ACTIVE -> {
                        thinkingWatchdogJob?.cancel()
                        speakingWatchdogJob?.cancel()
                        val target = if (io?.listening == true) Phase.LISTENING else Phase.IDLE
                        setPhase(target, reason = detail.ifBlank { "live_active" })
                    }
                    LiveSessionPhase.USER_SPEAKING -> {
                        windowJob?.cancel()
                        idleJob?.cancel()
                        lastVoiceActivityAtMs = System.currentTimeMillis()
                        setPhase(Phase.LISTENING, reason = detail.ifBlank { "live_user_speaking" })
                    }
                    LiveSessionPhase.GEMINI_SPEAKING -> {
                        thinkingWatchdogJob?.cancel()
                        speakingGeneration.incrementAndGet()
                        requestTransientVoiceFocus()
                        setPhase(Phase.SPEAKING, reason = detail.ifBlank { "live_gemini_speaking" })
                        armSpeakingWatchdog()
                    }
                    LiveSessionPhase.TOOL_EXECUTING -> {
                        agentRunActive = true
                        setPhase(Phase.THINKING, detail, reason = "live_tool_executing", sessionStateOverride = VoiceSessionState.EXECUTING)
                        armThinkingWatchdog()
                    }
                    LiveSessionPhase.INTERRUPTED -> {
                        speakingGeneration.incrementAndGet()
                        speakingWatchdogJob?.cancel()
                        setPhase(Phase.LISTENING, reason = "confirmed_barge_in", sessionStateOverride = VoiceSessionState.INTERRUPTED)
                    }
                    LiveSessionPhase.RECONNECTING -> {
                        setPhase(Phase.CONNECTING, reason = detail.ifBlank { "live_reconnecting" }, sessionStateOverride = VoiceSessionState.RECONNECTING)
                    }
                    LiveSessionPhase.SESSION_ENDED -> {
                        if (io is LiveVoice) {
                            io = null
                            abandonVoiceFocus()
                            CommAudio.leave(context)
                            setPhase(Phase.OFF, reason = "live_session_ended")
                        }
                    }
                    LiveSessionPhase.ERROR -> {
                        thinkingWatchdogJob?.cancel()
                        speakingWatchdogJob?.cancel()
                        io?.close()
                        io = null
                        abandonVoiceFocus()
                        CommAudio.leave(context)
                        setPhase(Phase.OFF, reason = detail.ifBlank { "live_error" }, sessionStateOverride = VoiceSessionState.ERROR)
                    }
                }
            }
        }

        override fun onLiveFailure(failure: LiveFailure) {
            _liveFailure.value = failure
            scope.launch { liveCallbacks?.onLiveFailure(failure) }
        }

        override fun onBargeInEvaluated(confirmed: Boolean, reason: String) {
            lastBargeInDecision = "${if (confirmed) "accepted" else "rejected"}:$reason"
            if (!confirmed && reason.contains("echo")) {
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
                    context = context,
                    event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                        sessionId = sessionId,
                        turnSeq = turnCounter.get(),
                        previousState = _sessionState.value.name,
                        currentState = _sessionState.value.name,
                        reason = "echo_suppressed_during_speaking",
                        micStatus = if (io?.listening == true) "open" else "closed",
                        vadResult = lastVadResult,
                        echoDetected = true,
                        bargeInDecision = lastBargeInDecision,
                    ),
                )
            }
        }

        override fun onReconnecting(reason: String) {
            if (io != null) {
                _sessionState.value = VoiceSessionState.RECONNECTING
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
                    context = context,
                    event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                        sessionId = sessionId,
                        turnSeq = turnCounter.get(),
                        previousState = _sessionState.value.name,
                        currentState = VoiceSessionState.RECONNECTING.name,
                        reason = reason,
                        micStatus = if (io?.listening == true) "open" else "closed",
                    ),
                )
            }
        }

        override fun onReconnected() {
            if (io != null && _sessionState.value == VoiceSessionState.RECONNECTING) {
                val restored = defaultSessionStateFor(_phase.value)
                _sessionState.value = restored
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
                    context = context,
                    event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                        sessionId = sessionId,
                        turnSeq = turnCounter.get(),
                        previousState = VoiceSessionState.RECONNECTING.name,
                        currentState = restored.name,
                        reason = "reconnected",
                        micStatus = if (io?.listening == true) "open" else "closed",
                    ),
                )
            }
        }

        override fun onSpoken(completed: Boolean) {
            onSpokenWithReason(completed, if (completed) "natural_completion" else "interrupted")
        }

        override fun onSpokenWithReason(completed: Boolean, reason: String) {
            val spGen = speakingGeneration.get()
            scope.launch { spoken(completed, reason, spGen) }
        }

        override fun onLevel(level: Float) {
            _level.value = level
            if (_phase.value == Phase.LISTENING && level >= ACTIVE_SPEECH_LEVEL) {
                lastVoiceActivityAtMs = System.currentTimeMillis()
            }
        }

        override fun onTrouble(message: String) {
            Log.w(TAG, message)
            _trouble.value = message
            if (io is LiveVoice) {
                // Gemini Live errors NEVER silently fall back to LocalVoice; they stay cleanly in ERROR state.
                return
            }
            if (_phase.value == Phase.LISTENING || _phase.value == Phase.THINKING) {
                quiet(keepStandbyWake = true)
            }
        }

        override fun onIdleNoiseTimeout() {
            // Unlimited active listening: enter Standby ONLY when the user speaks "Standby" or pauses manually.
        }
    }

    fun sendLiveUserText(text: String): Boolean {
        val voice = io as? LiveVoice ?: return false
        voice.sendUserText(text)
        return true
    }

    /**
     * Open the conversation. With [greet], AURA greets in its active voice and then listens.
     * Calling while open reopens the mic or injects [initialUserTurn] when using Gemini Live.
     */
    fun start(greet: Boolean, listenOnOpen: Boolean = true, initialUserTurn: String? = null) {
        if (active) {
            if (!initialUserTurn.isNullOrBlank() && sendLiveUserText(initialUserTurn)) {
                if (listenOnOpen) listen(reason = "wake_command_active_live")
                return
            }
            if (listenOnOpen) listen(reason = "restart_active_session")
            return
        }
        sessionId = java.util.UUID.randomUUID().toString()
        turnCounter.set(0L)
        _trouble.value = null
        _liveFailure.value = null
        _livePhase.value = LiveSessionPhase.CONNECTING
        setPhase(Phase.CONNECTING, reason = "session_start", sessionStateOverride = VoiceSessionState.RECONNECTING)
        opening = scope.launch {
            val config = CompanionConfig(context)
            val wantsLive = config.useGeminiLive
            val key = config.byokKey()
            if (wantsLive && key.isNullOrBlank()) {
                val failure = LiveErrorClassifier.noApiKey()
                listener.onLiveFailure(failure)
                val tamil = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(context)
                _trouble.value = failure.localizedMessage(tamil)
                _livePhase.value = LiveSessionPhase.ERROR
                clearQueuedBeforeOpen()
                setPhase(Phase.OFF, reason = "live_missing_api_key", sessionStateOverride = VoiceSessionState.ERROR)
                return@launch
            }
            val voice = chooseVoice()
            if (!voice.open()) {
                voice.close()
                clearQueuedBeforeOpen()
                if (voice !is LiveVoice) {
                    _livePhase.value = LiveSessionPhase.ERROR
                    setPhase(Phase.OFF, reason = "voice_open_failed", sessionStateOverride = VoiceSessionState.ERROR)
                }
                // For LiveVoice: onLiveFailure + ERROR state were already emitted explicitly — NEVER silently fall back to LocalVoice!
                return@launch
            }
            io = voice
            val queued = queuedReplyBeforeOpen
            val queuedChunks = synchronized(queuedStreamChunksBeforeOpen) {
                queuedStreamChunksBeforeOpen.toList().also { queuedStreamChunksBeforeOpen.clear() }
            }
            val queuedFinish = queuedStreamFinishBeforeOpen
            val finishRequested = queuedStreamFinishRequested
            clearQueuedBeforeOpen()
            when {
                !initialUserTurn.isNullOrBlank() && voice is LiveVoice -> {
                    voice.sendUserText(initialUserTurn)
                    if (listenOnOpen) listen(reason = "wake_command_live")
                    else setPhase(Phase.THINKING, initialUserTurn.take(40), reason = "wake_command_live")
                }
                queued != null -> reply(queued.first, queued.second)
                queuedChunks.isNotEmpty() -> {
                    val runningText = StringBuilder()
                    queuedChunks.forEachIndexed { idx, (chunk, flushFlag) ->
                        if (runningText.isNotEmpty()) runningText.append(' ')
                        runningText.append(chunk)
                        replyChunk(chunk, flushFlag || idx == 0, runningText.toString(), queuedFinish?.second ?: After.FOLLOW_UP)
                    }
                    if (finishRequested && queuedFinish != null) {
                        finishStreamReply(queuedFinish.first.ifBlank { runningText.toString() }, queuedFinish.second)
                    }
                }
                finishRequested && queuedFinish != null -> applyAfter(queuedFinish.second, reason = "empty_stream_reply")
                greet -> {
                    if (voice is LiveVoice && listenOnOpen) {
                        listen(reason = "live_greet_duplex_open")
                        voice.say(greeting())
                    } else {
                        reply(greeting(), After.FOLLOW_UP)
                    }
                }
                listenOnOpen -> listen(reason = "initial_listen")
                else -> setPhase(Phase.THINKING, reason = "wake_command_queued")
            }
        }
    }

    private fun clearQueuedBeforeOpen() {
        queuedReplyBeforeOpen = null
        synchronized(queuedStreamChunksBeforeOpen) { queuedStreamChunksBeforeOpen.clear() }
        queuedStreamFinishBeforeOpen = null
        queuedStreamFinishRequested = false
    }

    /** Open the mic indefinitely until the person speaks, says "Standby", or taps Pause (zero timeout). */
    fun listen(
        @Suppress("UNUSED_PARAMETER") windowMs: Long? = null,
        reason: String = "listen_requested",
    ) {
        clearQueuedBeforeOpen()
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        speakingGeneration.incrementAndGet()
        val voice = io ?: return
        if (voice.speaking) voice.stopSpeaking()
        requestTransientVoiceFocus()
        userSpeakingNow = false
        lastVoiceActivityAtMs = System.currentTimeMillis()
        _hearing.value = ""
        ControlLockStore.shared.userWithAura = true
        setPhase(Phase.LISTENING, reason = reason)
        listenPrepJob = scope.launch {
            standbyWake.stopAndAwaitRelease()
            if (io !== voice || _phase.value != Phase.LISTENING) return@launch
            voice.listen(true)
        }
    }

    /** Enter unlimited Standby (`IDLE`) listening silently for "Hey Zara" or offline "Hey AURA". */
    fun quiet(keepStandbyWake: Boolean = true) {
        clearQueuedBeforeOpen()
        opening?.cancel()
        opening = null
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        speakingGeneration.incrementAndGet()
        standbyWake.stop()
        io?.listen(false)
        io?.stopSpeaking()
        abandonVoiceFocus()
        CommAudio.leave(context)
        userSpeakingNow = false
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        _level.value = 0f
        if (io != null) {
            setPhase(Phase.IDLE, reason = "enter_standby")
            if (keepStandbyWake) armStandbyWake()
        } else if (_phase.value == Phase.CONNECTING) {
            setPhase(Phase.OFF, reason = "standby_cancelled_connect")
        }
    }

    private fun armStandbyWake() {
        standbyWake.start { trailing ->
            scope.launch {
                if (_phase.value != Phase.IDLE || io == null || opening?.isActive == true) return@launch
                Log.i(TAG, "Woke from Standby via voice (trailing=${trailing != null})")
                _sessionState.value = VoiceSessionState.WAKE_DETECTED
                standbyWake.stopAndAwaitRelease()
                if (!trailing.isNullOrBlank()) {
                    if (io is LiveVoice) {
                        sendLiveUserText(trailing)
                        listen(reason = "wake_word_detected_live")
                    } else {
                        heard(trailing)
                    }
                } else {
                    listen(reason = "wake_word_detected")
                }
            }
        }
    }

    fun reply(text: String, then: After) {
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        standbyWake.stop()
        userSpeakingNow = false
        val voice = io
        if (voice == null) {
            if (opening?.isActive == true && text.isNotBlank()) {
                queuedReplyBeforeOpen = text to then
            }
            return
        }
        if (text.isBlank()) {
            applyAfter(then, reason = "empty_reply")
            return
        }
        speakingGeneration.incrementAndGet()
        after = then
        lastSpokenText = text
        lastSpokenAtMs = System.currentTimeMillis()
        windowJob?.cancel()
        idleJob?.cancel()
        requestTransientVoiceFocus()
        setPhase(Phase.SPEAKING, text.take(40), reason = "reply_started")
        armSpeakingWatchdog()
        if (voice.supportsBargeIn) {
            if (!voice.listening) voice.listen(true)
        } else {
            if (voice.listening) voice.listen(false)
        }
        ControlLockStore.shared.userWithAura = true
        voice.say(text)
    }

    /** Stream one sentence chunk of a conversational reply so TTS begins immediately. */
    fun replyChunk(chunk: String, isFirst: Boolean, fullSoFar: String, then: After) {
        if (chunk.isBlank()) return
        val voice = io
        if (voice == null) {
            if (opening?.isActive == true) {
                synchronized(queuedStreamChunksBeforeOpen) {
                    queuedStreamChunksBeforeOpen += chunk to isFirst
                }
                queuedStreamFinishBeforeOpen = fullSoFar to then
            }
            return
        }
        if (isFirst) {
            listenPrepJob?.cancel()
            thinkingWatchdogJob?.cancel()
            standbyWake.stop()
            userSpeakingNow = false
            speakingGeneration.incrementAndGet()
        } else if (_phase.value != Phase.SPEAKING) {
            return
        }
        after = then
        lastSpokenText = fullSoFar
        lastSpokenAtMs = System.currentTimeMillis()
        if (isFirst) {
            windowJob?.cancel()
            idleJob?.cancel()
            requestTransientVoiceFocus()
            setPhase(Phase.SPEAKING, chunk.take(40), reason = "stream_reply_started")
            armSpeakingWatchdog()
            if (voice.supportsBargeIn) {
                if (!voice.listening) voice.listen(true)
            } else {
                if (voice.listening) voice.listen(false)
            }
            ControlLockStore.shared.userWithAura = true
        } else {
            armSpeakingWatchdog()
        }
        voice.sayChunk(chunk, flush = isFirst)
    }

    /** Finish a streamed reply so follow-up listening resumes right after queued chunks complete. */
    fun finishStreamReply(fullText: String, then: After) {
        val voice = io
        if (voice == null) {
            if (opening?.isActive == true) {
                queuedStreamFinishBeforeOpen = fullText to then
                queuedStreamFinishRequested = true
            }
            return
        }
        after = then
        if (fullText.isBlank()) {
            applyAfter(then, reason = "empty_stream_reply")
            return
        }
        lastSpokenText = fullText
        lastSpokenAtMs = System.currentTimeMillis()
        armSpeakingWatchdog()
        voice.finishSayStream()
    }

    /** A short line while the brain works ("On it"), only if nobody is talking. */
    fun note(text: String) {
        val voice = io ?: return
        if (voice.speaking || _phase.value == Phase.LISTENING) return
        after = After.FOLLOW_UP
        lastSpokenText = text
        lastSpokenAtMs = System.currentTimeMillis()
        setPhase(Phase.SPEAKING, text.take(40))
        if (!voice.supportsBargeIn && voice.listening) voice.listen(false)
        voice.say(text)
    }

    /** The brain is working on what was heard. */
    fun thinking() {
        if (io != null) setPhase(Phase.THINKING)
    }

    fun stopSpeaking() = io?.stopSpeaking()

    /** End the conversation and release the mic, the speaker and any Live connection. */
    fun end() {
        clearQueuedBeforeOpen()
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        speakingGeneration.incrementAndGet()
        standbyWake.release()
        opening?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        userSpeakingNow = false
        agentRunActive = false
        io?.close()
        io = null
        abandonVoiceFocus()
        CommAudio.leave(context)
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        _level.value = 0f
        _livePhase.value = LiveSessionPhase.IDLE
        _liveFailure.value = null
        _liveModelLabel.value = null
        setPhase(Phase.OFF, reason = "session_ended")
    }

    private fun heard(text: String) {
        val clean = text.trim()
        // Never let stale async STT callbacks from a non-barge-in engine (or speaker tail echo)
        // interrupt active SPEAKING!
        if (_phase.value == Phase.SPEAKING) {
            Log.w(TAG, "Ignored stale/unconfirmed transcript while SPEAKING: '${clean.take(40)}'")
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
                context = context,
                event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                    sessionId = sessionId,
                    turnSeq = turnCounter.get(),
                    previousState = VoiceSessionState.SPEAKING.name,
                    currentState = VoiceSessionState.SPEAKING.name,
                    reason = "blocked_transcript_while_speaking",
                    echoDetected = isLikelyEcho(clean, lastSpokenText),
                ),
            )
            return
        }
        // Drop speaker-tail acoustic echo matching what Zara AI just said within 3.5 seconds.
        val sinceSpoken = System.currentTimeMillis() - lastSpokenAtMs
        if (clean.length < 2 ||
            (sinceSpoken in 0L..ECHO_GUARD_MS &&
                (isLikelyEcho(clean, lastSpokenText) || com.aura.aura_ui.zara.VoiceSessionContext.shared.isRecentAssistantContamination(clean)))
        ) {
            Log.d(TAG, "Dropped likely self-echo or noise: '$clean'")
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.recordStateTransition(
                context = context,
                event = com.aura.aura_ui.zara.VoiceStateTransitionRecord(
                    sessionId = sessionId,
                    turnSeq = turnCounter.get(),
                    previousState = _sessionState.value.name,
                    currentState = VoiceSessionState.LISTENING.name,
                    reason = "dropped_self_echo",
                    echoDetected = true,
                ),
            )
            if (io != null && _phase.value != Phase.SPEAKING) {
                io?.listen(false)
                listen(reason = "echo_filtered_relisten")
            }
            return
        }
        turnCounter.incrementAndGet()
        listenPrepJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        userSpeakingNow = false
        io?.listen(false)
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        _sessionState.value = VoiceSessionState.PROCESSING
        setPhase(Phase.THINKING, clean.take(40), reason = "utterance_received")
        armThinkingWatchdog()
        AgentStatusRegistry.setHeard(clean)
        brain.onHeard(clean)
    }

    private fun isLikelyEcho(heard: String, spoken: String): Boolean =
        com.aura.aura_ui.zara.VoiceSessionContext.isLikelyEchoContamination(
            heardText = heard,
            spokenText = spoken,
            hasPendingClarification = com.aura.aura_ui.zara.VoiceSessionContext.shared.peekPendingClarification() != null,
        )

    private fun spoken(completed: Boolean, reason: String = if (completed) "natural_completion" else "interrupted", spGen: Long = speakingGeneration.get()) {
        // Ignore stale callbacks after a newer reply, listen, quiet, or end superseded this turn.
        if (spGen != speakingGeneration.get()) {
            Log.d(TAG, "Ignored stale onSpoken(completed=$completed, reason=$reason, gen=$spGen != ${speakingGeneration.get()})")
            return
        }
        if (reason.startsWith("superseded") || reason == "explicit_stop_speaking") {
            return
        }
        if (_phase.value != Phase.SPEAKING) {
            Log.d(TAG, "Ignored onSpoken($completed, $reason) while phase=${_phase.value}")
            return
        }
        speakingWatchdogJob?.cancel()
        lastSpokenAtMs = System.currentTimeMillis()
        if (!completed) {
            if (after == After.CALL_HANDOFF || after == After.CLOSE) {
                applyAfter(after, reason = reason)
                return
            }
            val isGenuineBargeIn = reason == "confirmed_barge_in" || reason == "server_interrupted"
            if (isGenuineBargeIn) {
                _sessionState.value = VoiceSessionState.INTERRUPTED
                if (io?.listening == true) {
                    setPhase(Phase.LISTENING, reason = reason, sessionStateOverride = VoiceSessionState.LISTENING)
                } else {
                    listen(reason = reason)
                }
            } else {
                // Unexpected TTS / audio failure: record explicitly and recover safely to LISTENING.
                setPhase(
                    Phase.LISTENING,
                    reason = reason,
                    sessionStateOverride = VoiceSessionState.LISTENING,
                    unexpectedExit = true,
                )
                if (io?.listening != true) listen(reason = reason)
            }
            return
        }
        applyAfter(after, reason = reason)
    }

    private fun applyAfter(then: After, reason: String = "natural_completion") {
        when (then) {
            After.FOLLOW_UP -> listen(reason = if (reason == "natural_completion") "after_follow_up" else reason)
            After.ANSWER -> listen(reason = if (reason == "natural_completion") "after_answer" else reason)
            After.CLOSE -> quiet()
            After.CALL_HANDOFF -> end()
        }
    }

    private fun chooseVoice(): VoiceIo {
        val config = CompanionConfig(context)
        val key = config.byokKey()
        return if (config.useGeminiLive && !key.isNullOrBlank()) {
            LiveVoice(context, key, config.voice(), ::vocabulary, scope, listener)
        } else {
            LocalVoice(context, scope, listener)
        }
    }

    /** Words the transcriber should expect: Zara identity, popular apps, Tanglish actions/media, and saved contact names. */
    private fun vocabulary(): List<String> {
        val base = listOf(
            "Zara", "Zara AI", "Hexvora", "ஜாரா",
            "WhatsApp", "YouTube", "youtubela", "Camera", "Settings", "Chrome", "Phone", "Bluetooth", "Spotify",
            "pannu", "panni", "podu", "thira", "kaattu", "sollu", "anuppu", "anuppunga", "paru", "kelu",
            "allow", "approve", "send", "edit", "cancel", "download", "NEET", "maathu", "vendam",
            "athaye", "indha", "oru", "apram", "nalaikku", "innikku", "video", "song", "comedy",
            "previous", "continue", "Anirudh", "AR Rahman", "Vadivelu", "standby",
            "நன்றி", "வணக்கம்", "புரியல", "விளக்கு", "ஆமா", "இல்ல", "சரி", "அனுப்பு", "மாத்து",
        )
        val contacts = runCatching { com.aura.aura_ui.zara.AudioTranscriber.safeContactNameHints(context) }
            .getOrDefault(emptyList())
        return (base + contacts).distinct().take(VOCABULARY_MAX)
    }

    private fun greeting(): String {
        val hour = java.time.LocalTime.now().hour
        if (com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(context)) {
            val part = when (hour) {
                in 5..11 -> "காலை வணக்கம்"
                in 12..16 -> "மதிய வணக்கம்"
                else -> "மாலை வணக்கம்"
            }
            return "Hey! $part! நான் ஜாரா. சொல்லுங்க, என்ன help வேணும்?"
        }
        val part = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        return "$part! Hey, I'm Zara. How can I help you today?"
    }

    private companion object {
        const val TAG = "VoiceLoop"
        const val ACTIVE_SPEECH_LEVEL = 0.025f
        const val ECHO_GUARD_MS = 3_500L
        const val VOCABULARY_MAX = 100
        const val THINKING_WATCHDOG_MS = 35_000L
        const val AGENT_THINKING_WATCHDOG_MS = 180_000L
        const val SPEAKING_WATCHDOG_MS = 28_000L
    }
}
