package com.aura.aura_ui.voice

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.research.TaskResearch
import com.aura.aura_ui.agent.conversation.CompanionConfig
import com.aura.aura_ui.services.AgentStatusRegistry
import com.aura.aura_ui.services.ControlLockStore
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
) {
    /** Where finished utterances go. The overlay routes them: an answer, a change to the running task, or a new task. */
    fun interface Brain {
        fun onHeard(text: String)
    }

    enum class Phase { OFF, CONNECTING, LISTENING, THINKING, SPEAKING, IDLE }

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

    private fun setPhase(newPhase: Phase, detail: String? = null) {
        _phase.value = newPhase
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
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                if (voiceAudioFocusRequest == null) {
                    voiceAudioFocusRequest = android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                    ).setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).setOnAudioFocusChangeListener { }.build()
                }
                voiceAudioFocusRequest?.let { am.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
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
        }
    }

    private fun armThinkingWatchdog() {
        thinkingWatchdogJob?.cancel()
        val timeout = if (agentRunActive) AGENT_THINKING_WATCHDOG_MS else THINKING_WATCHDOG_MS
        thinkingWatchdogJob = scope.launch {
            delay(timeout)
            if (_phase.value == Phase.THINKING && !agentRunActive && io != null) {
                Log.w(TAG, "Thinking watchdog fired after ${timeout}ms — recovering cleanly to LISTENING")
                _trouble.value = "Request timed out — I'm listening again."
                listen()
            }
        }
    }

    private fun armSpeakingWatchdog() {
        speakingWatchdogJob?.cancel()
        speakingWatchdogJob = scope.launch {
            delay(SPEAKING_WATCHDOG_MS)
            if (_phase.value == Phase.SPEAKING && io != null) {
                Log.w(TAG, "Speaking watchdog fired after ${SPEAKING_WATCHDOG_MS}ms — recovering cleanly")
                io?.stopSpeaking()
                applyAfter(after)
            }
        }
    }

    /** True from [start] until [end]. */
    val active: Boolean get() = io != null || opening?.isActive == true

    val isIdle: Boolean get() = _phase.value == Phase.IDLE
    val isSpeaking: Boolean get() = _phase.value == Phase.SPEAKING
    val isListening: Boolean get() = _phase.value == Phase.LISTENING

    val usesLive: Boolean get() = io is LiveVoice

    private val listener: VoiceIo.Listener = object : VoiceIo.Listener {
        override fun onUserSpeech(started: Boolean) {
            userSpeakingNow = started
            lastVoiceActivityAtMs = System.currentTimeMillis()
            if (started) {
                windowJob?.cancel()
                idleJob?.cancel()
                if (_phase.value != Phase.SPEAKING) setPhase(Phase.LISTENING)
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
        }

        override fun onSpoken(completed: Boolean) {
            scope.launch { spoken(completed) }
        }

        override fun onLevel(level: Float) {
            _level.value = level
            if (_phase.value == Phase.LISTENING && level >= ACTIVE_SPEECH_LEVEL) {
                lastVoiceActivityAtMs = System.currentTimeMillis()
            }
        }

        override fun onTrouble(message: String) {
            Log.w(TAG, message)
            if (message.startsWith("LIVE_LINK_LOST:")) {
                val cleanMsg = message.removePrefix("LIVE_LINK_LOST:")
                _trouble.value = cleanMsg
                scope.launch {
                    val current = io
                    if (current is LiveVoice) {
                        current.close()
                        val fallback: VoiceIo = LocalVoice(context, scope, listener)
                        if (fallback.open()) {
                            io = fallback
                            Log.i(TAG, "Recovered from dropped Gemini Live session via LocalVoice fallback")
                            listen()
                        } else {
                            fallback.close()
                            io = null
                            setPhase(Phase.OFF)
                        }
                    }
                }
                return
            }
            _trouble.value = message
            if (_phase.value == Phase.LISTENING || _phase.value == Phase.THINKING) {
                quiet(keepStandbyWake = true)
            }
        }

        override fun onIdleNoiseTimeout() {
            // Unlimited active listening: enter Standby ONLY when the user speaks "Standby" or pauses manually.
        }
    }

    /**
     * Open the conversation. With [greet], AURA says hello first and then listens; otherwise it
     * just listens. Calling it while open only reopens the mic.
     */
    fun start(greet: Boolean) {
        if (active) {
            listen()
            return
        }
        _trouble.value = null
        setPhase(Phase.CONNECTING)
        opening = scope.launch {
            val voice = chooseVoice()
            if (!voice.open()) {
                voice.close()
                setPhase(Phase.OFF)
                return@launch
            }
            io = voice
            if (greet) reply(greeting(), After.FOLLOW_UP) else listen()
        }
    }

    /** Open the mic indefinitely until the person speaks, says "Standby", or taps Pause (zero timeout). */
    fun listen(@Suppress("UNUSED_PARAMETER") windowMs: Long? = null) {
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        val voice = io ?: return
        if (voice.speaking) voice.stopSpeaking()
        requestTransientVoiceFocus()
        userSpeakingNow = false
        lastVoiceActivityAtMs = System.currentTimeMillis()
        _hearing.value = ""
        ControlLockStore.shared.userWithAura = true
        setPhase(Phase.LISTENING)
        listenPrepJob = scope.launch {
            standbyWake.stopAndAwaitRelease()
            if (io !== voice || _phase.value != Phase.LISTENING) return@launch
            voice.listen(true)
        }
    }

    /** Enter unlimited Standby (`IDLE`) listening silently for "Hey Zara" or offline "Hey AURA". */
    fun quiet(keepStandbyWake: Boolean = true) {
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        standbyWake.stop()
        io?.listen(false)
        abandonVoiceFocus()
        userSpeakingNow = false
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        _level.value = 0f
        if (io != null) {
            setPhase(Phase.IDLE)
            if (keepStandbyWake) armStandbyWake()
        }
    }

    private fun armStandbyWake() {
        standbyWake.start { trailing ->
            scope.launch {
                if (_phase.value != Phase.IDLE || io == null) return@launch
                Log.i(TAG, "Woke from Standby via voice (trailing=${trailing != null})")
                standbyWake.stopAndAwaitRelease()
                if (!trailing.isNullOrBlank()) {
                    heard(trailing)
                } else {
                    listen()
                }
            }
        }
    }

    /**
     * Speak [text], then do [then] with the mic. Keeps the mic open during speech only when the
     * voice backend supports echo-cancelled barge-in; otherwise pauses it cleanly and reopens right
     * after speaking finishes so continuous follow-up never stalls.
     */
    fun reply(text: String, then: After) {
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        standbyWake.stop()
        userSpeakingNow = false
        val voice = io ?: return
        if (text.isBlank()) {
            applyAfter(then)
            return
        }
        after = then
        lastSpokenText = text
        lastSpokenAtMs = System.currentTimeMillis()
        windowJob?.cancel()
        idleJob?.cancel()
        requestTransientVoiceFocus()
        setPhase(Phase.SPEAKING, text.take(40))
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
        if (isFirst) {
            listenPrepJob?.cancel()
            thinkingWatchdogJob?.cancel()
            standbyWake.stop()
            userSpeakingNow = false
        }
        val voice = io ?: return
        if (chunk.isBlank()) return
        after = then
        lastSpokenText = fullSoFar
        lastSpokenAtMs = System.currentTimeMillis()
        if (isFirst) {
            windowJob?.cancel()
            idleJob?.cancel()
            requestTransientVoiceFocus()
            setPhase(Phase.SPEAKING, chunk.take(40))
            armSpeakingWatchdog()
            if (voice.supportsBargeIn) {
                if (!voice.listening) voice.listen(true)
            } else {
                if (voice.listening) voice.listen(false)
            }
            ControlLockStore.shared.userWithAura = true
        }
        voice.sayChunk(chunk, flush = isFirst)
    }

    /** Finish a streamed reply so follow-up listening resumes right after queued chunks complete. */
    fun finishStreamReply(fullText: String, then: After) {
        val voice = io ?: return
        after = then
        if (fullText.isBlank()) {
            applyAfter(then)
            return
        }
        lastSpokenText = fullText
        lastSpokenAtMs = System.currentTimeMillis()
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
        listenPrepJob?.cancel()
        thinkingWatchdogJob?.cancel()
        speakingWatchdogJob?.cancel()
        standbyWake.release()
        opening?.cancel()
        windowJob?.cancel()
        idleJob?.cancel()
        userSpeakingNow = false
        agentRunActive = false
        io?.close()
        io = null
        abandonVoiceFocus()
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        _level.value = 0f
        setPhase(Phase.OFF)
    }

    private fun heard(text: String) {
        val clean = text.trim()
        // Drop speaker-tail acoustic echo matching what Zara AI just said within 3 seconds.
        val sinceSpoken = System.currentTimeMillis() - lastSpokenAtMs
        if (clean.length < 2 ||
            (sinceSpoken in 0L..ECHO_GUARD_MS &&
                (isLikelyEcho(clean, lastSpokenText) || com.aura.aura_ui.zara.VoiceSessionContext.shared.isRecentAssistantContamination(clean)))
        ) {
            Log.d(TAG, "Dropped likely self-echo or noise: '$clean'")
            if (io != null && _phase.value != Phase.SPEAKING) listen()
            return
        }
        listenPrepJob?.cancel()
        speakingWatchdogJob?.cancel()
        windowJob?.cancel()
        userSpeakingNow = false
        io?.listen(false)
        ControlLockStore.shared.userWithAura = false
        _hearing.value = ""
        setPhase(Phase.THINKING, clean.take(40))
        armThinkingWatchdog()
        AgentStatusRegistry.setHeard(clean)
        brain.onHeard(clean)
    }

    private fun isLikelyEcho(heard: String, spoken: String): Boolean {
        if (spoken.isBlank()) return false
        val h = heard.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ").trim()
        val s = spoken.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ").trim()
        if (h.length >= 3 && s.contains(h)) return true
        val hWords = h.split(Regex("\\s+")).filter { it.length >= 2 }
        val sWords = s.split(Regex("\\s+")).toSet()
        return hWords.isNotEmpty() && hWords.all { it in sWords }
    }

    private fun spoken(completed: Boolean) {
        speakingWatchdogJob?.cancel()
        lastSpokenAtMs = System.currentTimeMillis()
        if (!completed) {
            // Cut off: the person is talking, so keep listening indefinitely.
            if (io?.listening == true) {
                setPhase(Phase.LISTENING)
            } else {
                listen()
            }
            return
        }
        applyAfter(after)
    }

    private fun applyAfter(then: After) {
        when (then) {
            After.FOLLOW_UP, After.ANSWER -> listen()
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

    /** Words the transcriber should expect: Zara AI identity and common popular apps (no obscure launcher bias). */
    private fun vocabulary(): List<String> =
        listOf("Zara", "Zara AI", "Mohanraj", "Hexvora", "ஜாரா", "WhatsApp", "YouTube", "Camera", "Settings", "Chrome", "Phone")
            .distinct().take(VOCABULARY_MAX)

    private fun greeting(): String {
        val hour = java.time.LocalTime.now().hour
        if (com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(context)) {
            val part = when (hour) {
                in 5..11 -> "காலை வணக்கம்"
                in 12..16 -> "மதிய வணக்கம்"
                else -> "மாலை வணக்கம்"
            }
            return "$part! நான் ஜாரா. சொல்லுங்க, என்ன செய்யட்டும்?"
        }
        val part = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        return "$part. What can I do for you?"
    }

    private companion object {
        const val TAG = "VoiceLoop"
        const val ACTIVE_SPEECH_LEVEL = 0.025f
        const val ECHO_GUARD_MS = 3_500L
        const val VOCABULARY_MAX = 100
        const val THINKING_WATCHDOG_MS = 35_000L
        const val AGENT_THINKING_WATCHDOG_MS = 180_000L
        const val SPEAKING_WATCHDOG_MS = 30_000L
    }
}
