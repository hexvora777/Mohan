package com.aura.aura_ui.voice

import com.aura.aura_ui.voice.live.LiveEvent
import com.aura.aura_ui.voice.live.LiveWire
import com.aura.aura_ui.zara.VoiceStateTransitionRecord
import com.aura.aura_ui.zara.ZaraDiagnosticTracer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests covering Critical Voice State Management, False Interruption Prevention,
 * Barge-In Discrimination, LiveWire event fencing, and State Transition Telemetry.
 */
class BargeInGateTest {

    @After
    fun tearDown() {
        ZaraDiagnosticTracer.clearForTest()
    }

    @Test
    fun `TEST A - 20 second response with speaker echo and silence never triggers false interruption`() {
        val gate = BargeInGate()
        val sayAt = 10_000L
        var now = sayAt

        // Phase 1: pre-playback window (before first PCM frame drains)
        while (now < sayAt + 500L) {
            val d = gate.evaluate(
                nowMs = now,
                isSpeaking = true,
                sayStartedAtMs = sayAt,
                playbackStartedAtMs = 0L,
                vadSpeechActive = true,
                micRms = 0.09f,
                recentSpeakerRms = 0f,
            )
            assertFalse("Must never interrupt before playback starts", d.confirmed)
            assertEquals("awaiting_playback_start", d.reason)
            now += 40L
        }

        // Phase 2: playback started across 20 full seconds with periodic loudspeaker echo bursts (160ms)
        val playbackAt = now
        val endAt = playbackAt + 20_000L
        while (now < endAt) {
            val inBurst = ((now - playbackAt) % 2_000L) in 1_000L..1_160L
            val d = gate.evaluate(
                nowMs = now,
                isSpeaking = true,
                sayStartedAtMs = sayAt,
                playbackStartedAtMs = playbackAt,
                vadSpeechActive = inBurst,
                micRms = if (inBurst) 0.028f else 0.004f,
                recentSpeakerRms = 0.095f,
            )
            assertFalse("Loudspeaker echo burst at t=${now - playbackAt}ms caused false barge-in (${d.reason})", d.confirmed)
            now += 40L
        }
    }

    @Test
    fun `TEST B - sustained human vocal interruption past settle window confirms genuine barge-in`() {
        val gate = BargeInGate()
        val sayAt = 1_000L
        val playbackAt = 1_250L
        var now = playbackAt + 1_500L // past 900ms AEC settle window

        var confirmedAt: Long? = null
        // Simulate genuine user speech for 600ms at loud conversational RMS above speaker echo floor
        for (step in 0 until 15) {
            val d = gate.evaluate(
                nowMs = now,
                isSpeaking = true,
                sayStartedAtMs = sayAt,
                playbackStartedAtMs = playbackAt,
                vadSpeechActive = true,
                micRms = 0.085f,
                recentSpeakerRms = 0.045f,
            )
            if (d.confirmed && confirmedAt == null) {
                confirmedAt = step * 40L
            }
            now += 40L
        }

        assertTrue("Genuine sustained speech must confirm barge-in", confirmedAt != null)
        assertTrue("Must hold >= 360ms before confirming (confirmed at ${confirmedAt}ms)", confirmedAt!! >= 360L)
    }

    @Test
    fun `LiveWire parses turnComplete, interrupted, generationComplete, and audio cleanly`() {
        val frame = """
            {
              "serverContent": {
                "interrupted": true,
                "generationComplete": true,
                "turnComplete": true,
                "outputTranscription": {"text": "Hey there!"}
              }
            }
        """.trimIndent()
        val events = LiveWire.parse(frame)
        assertTrue(events.any { it is LiveEvent.Spoken && it.text == "Hey there!" })
        assertTrue(events.any { it === LiveEvent.Interrupted })
        assertTrue(events.any { it === LiveEvent.GenerationComplete })
        assertTrue(events.any { it === LiveEvent.TurnComplete })
    }

    @Test
    fun `Diagnostic tracer flags unexpected SPEAKING to LISTENING exit and scrubs PII`() {
        ZaraDiagnosticTracer.recordStateTransition(
            context = null,
            event = VoiceStateTransitionRecord(
                sessionId = "sess-1",
                turnSeq = 2L,
                previousState = "SPEAKING",
                currentState = "LISTENING",
                reason = "tts_unexpected_stop for 9876543210",
                micStatus = "open",
                vadResult = "speech_end",
                echoDetected = true,
                bargeInDecision = "rejected:below_echo_adaptive_floor",
                ttsStatus = "unexpected_interrupted",
                unexpectedExit = true,
            ),
        )
        val logged = ZaraDiagnosticTracer.recentTransitions(1).single()
        assertTrue(logged.unexpectedExit)
        assertTrue(logged.echoDetected)
        assertFalse(logged.reason.contains("9876543210"))
    }
}
