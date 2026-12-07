package com.aura.aura_ui.voice

/**
 * AURA's ears and mouth, with no brain: Gemini 3.8 Live ([com.aura.aura_ui.voice.live.LiveVoice]) or
 * Moonshine + Piper on the phone ([com.aura.aura_ui.voice.local.LocalVoice]).
 *
 * - Contract: the implementation decides nothing about what was said. It reports speech through
 *   [Listener] and speaks only the text given to [say]. [Listener] callbacks arrive on any thread.
 *   [open] once, then any number of [listen] / [say]; [close] ends it for good.
 * - Change together: [VoiceLoop], the only caller.
 */
import com.aura.aura_ui.voice.live.LiveFailure

/**
 * Authoritative lifecycle states for an authentic Gemini Live bidirectional voice session.
 */
enum class LiveSessionPhase {
    IDLE,
    WAKE_WORD_DETECTED,
    CONNECTING,
    LIVE_ACTIVE,
    USER_SPEAKING,
    GEMINI_SPEAKING,
    TOOL_EXECUTING,
    INTERRUPTED,
    RECONNECTING,
    SESSION_ENDED,
    ERROR,
}

interface VoiceIo {

    interface Listener {
        /** The person started or stopped speaking (local voice detection, or the server's). */
        fun onUserSpeech(started: Boolean) {}

        /** What has been heard so far of the current utterance; replaced, not appended. */
        fun onHearing(partial: String) {}

        /** One finished utterance (used by LocalVoice for unary agent execution). */
        fun onHeard(text: String) {}

        /** The words AURA has said so far of the current reply. */
        fun onSpeaking(words: String) {}

        /** A reply ended: [completed] false when it was cut off by the person or by [stopSpeaking]. */
        fun onSpoken(completed: Boolean) {}

        /** Extended completion callback carrying an explicit diagnostic reason. */
        fun onSpokenWithReason(completed: Boolean, reason: String) = onSpoken(completed)

        /** Assistant playback/chunk progress heartbeat so long replies never hit a fixed watchdog. */
        fun onSpeakingProgress() {}

        /** Called when the voice transport enters recovery/reconnection. */
        fun onReconnecting(reason: String) {}

        /** Called when transport setup/reconnection completes cleanly. */
        fun onReconnected() {}

        /** Called whenever barge-in evaluation confirms or rejects an interruption while speaking. */
        fun onBargeInEvaluated(confirmed: Boolean, reason: String) {}

        /** Mic or speaker level, 0..1, for the waveform. */
        fun onLevel(level: Float) {}

        /** Something the person should know (no connection, model missing). The voice stays usable when it can. */
        fun onTrouble(message: String) {}

        /** Prolonged ambient noise with no real speech detected — listener should return to standby. */
        fun onIdleNoiseTimeout() {}

        /** Authentic Gemini Live lifecycle transition (authoritative session coordinator). */
        fun onLivePhase(phase: LiveSessionPhase, detail: String = "") {}

        /** Resolved Gemini Live model name announced once WebSocket setup completes. */
        fun onLiveModelResolved(modelName: String, displayLabel: String) {}

        /** Native Gemini Live finalized user transcript (no unary STT/LLM hop needed). */
        fun onLiveUserTranscriptFinal(transcript: String) {}

        /** Native Gemini Live assistant turn finalized (matches audio spoken directly by Gemini). */
        fun onLiveAssistantTurnCompleted(transcript: String, completed: Boolean) {}

        /** Native Gemini Live tool call start/completion visibility for overlay pills and chat steps. */
        fun onLiveToolEvent(toolName: String, running: Boolean, ok: Boolean, summary: String) {}

        /** Typed Gemini Live failure (never silently masked by fallback to LocalVoice). */
        fun onLiveFailure(failure: LiveFailure) {}
    }

    /** Connect or load. False when this voice cannot work now; [Listener.onTrouble] or [Listener.onLiveFailure] says why. */
    suspend fun open(): Boolean

    /** Open or close the microphone. Closed means nothing is heard or sent anywhere. */
    fun listen(on: Boolean)

    val listening: Boolean

    /** True when the mic can stay open safely during speech (hardware/AEC duplex), false for Android SpeechRecognizer. */
    val supportsBargeIn: Boolean get() = true

    /** Send an explicit user text turn directly over a live conversational session (if supported). */
    fun sendUserText(text: String) {}

    /** Speak [text]. A reply already playing is replaced. */
    fun say(text: String)

    /** Queue a streamed sentence chunk; flush=true replaces current speech, flush=false appends cleanly. */
    fun sayChunk(text: String, flush: Boolean) = say(text)

    /** Signal end of a streamed chunk reply so [Listener.onSpoken] fires once all chunks finish. */
    fun finishSayStream() {}

    fun stopSpeaking()

    val speaking: Boolean

    fun close()
}
