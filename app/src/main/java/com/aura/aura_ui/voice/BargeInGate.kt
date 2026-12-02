package com.aura.aura_ui.voice

/**
 * Dual-signal sustained barge-in discriminator for active `SPEAKING` turns.
 *
 * Prevents Vivo/Android speakerphone acoustic echo leaks, brief coughs/clicks, and
 * pre-playback startup frames from triggering false `SPEAKING -> LISTENING` transitions
 * while preserving responsive genuine human interruption (~380 ms sustained speech).
 *
 * Pure JVM (zero Android dependencies) so all silence/echo/barge-in edge cases run in unit tests.
 */
class BargeInGate(
    private val settleAfterSayMs: Long = DEFAULT_SETTLE_MS,
    private val minSustainedSpeechMs: Long = DEFAULT_HOLD_MS,
    private val maxDropGraceMs: Long = DEFAULT_DROP_GRACE_MS,
    private val baseMicRmsFloor: Float = DEFAULT_MIN_MIC_RMS,
) {
    data class Decision(
        val confirmed: Boolean,
        val reason: String,
        val heldMs: Long,
        val micRms: Float,
        val speakerRms: Float,
    )

    private var speechHoldStartMs: Long = 0L
    private var lastSpeechFrameAtMs: Long = 0L

    fun reset() {
        speechHoldStartMs = 0L
        lastSpeechFrameAtMs = 0L
    }

    /**
     * Evaluate one captured audio chunk during active assistant output (`isSpeaking == true`).
     * Never confirms before speaker playback has actually started and settled past AEC convergence.
     */
    fun evaluate(
        nowMs: Long,
        isSpeaking: Boolean,
        sayStartedAtMs: Long,
        playbackStartedAtMs: Long,
        vadSpeechActive: Boolean,
        micRms: Float,
        recentSpeakerRms: Float,
    ): Decision {
        if (!isSpeaking) {
            reset()
            return Decision(false, "not_speaking", 0L, micRms, recentSpeakerRms)
        }
        // Before speaker audio starts flowing (playbackStartedAtMs == 0L) or within the AEC
        // settle window, NEVER treat incoming mic frames as a user interruption.
        if (sayStartedAtMs <= 0L || playbackStartedAtMs <= 0L) {
            reset()
            return Decision(false, "awaiting_playback_start", 0L, micRms, recentSpeakerRms)
        }
        val sincePlayback = nowMs - playbackStartedAtMs
        val sinceSay = nowMs - sayStartedAtMs
        if (sincePlayback < settleAfterSayMs || sinceSay < settleAfterSayMs) {
            reset()
            return Decision(false, "aec_settle_window", 0L, micRms, recentSpeakerRms)
        }

        // Echo-aware RMS threshold: while loudspeaker audio is playing strongly, require higher
        // vocal energy so residual loudspeaker leakage doesn't sustain a barge-in.
        val adaptiveFloor = maxOf(baseMicRmsFloor, recentSpeakerRms * ECHO_RATIO_MULTIPLIER)
        val vocalFrameDetected = vadSpeechActive && micRms >= adaptiveFloor

        if (!vocalFrameDetected) {
            val graceElapsed = if (lastSpeechFrameAtMs > 0L) nowMs - lastSpeechFrameAtMs else Long.MAX_VALUE
            if (speechHoldStartMs > 0L && graceElapsed <= maxDropGraceMs) {
                val held = nowMs - speechHoldStartMs
                return Decision(false, "holding_within_grace", held, micRms, recentSpeakerRms)
            }
            reset()
            val rejectReason = when {
                !vadSpeechActive -> "silence_or_no_vad"
                else -> "below_echo_adaptive_floor"
            }
            return Decision(false, rejectReason, 0L, micRms, recentSpeakerRms)
        }

        if (speechHoldStartMs == 0L) {
            speechHoldStartMs = nowMs
        }
        lastSpeechFrameAtMs = nowMs
        val heldMs = (nowMs - speechHoldStartMs).coerceAtLeast(0L)
        return if (heldMs >= minSustainedSpeechMs) {
            Decision(true, "confirmed_barge_in", heldMs, micRms, recentSpeakerRms)
        } else {
            Decision(false, "sustaining_candidate", heldMs, micRms, recentSpeakerRms)
        }
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 900L
        const val DEFAULT_HOLD_MS = 380L
        const val DEFAULT_DROP_GRACE_MS = 80L
        const val DEFAULT_MIN_MIC_RMS = 0.022f
        private const val ECHO_RATIO_MULTIPLIER = 0.35f
    }
}
