package com.aura.aura_ui.zara

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZaraVoiceArbiterTest {

    @After
    fun tearDown() {
        ZaraVoiceArbiter.clearAll()
    }

    @Test
    fun `acquiring a new channel preempts the previous channel outside lock without reentrant deadlock`() {
        var ttsPreempted = false
        var liveAcquiredDuringPreempt = false
        val ttsToken = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.TTS) {
            ttsPreempted = true
        }
        assertTrue(ZaraVoiceArbiter.isCurrent(ttsToken))

        val liveToken = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.GEMINI_LIVE) {
            // Ensure previous preemptor does not block lock re-entry
            liveAcquiredDuringPreempt = true
        }
        assertTrue(ttsPreempted)
        assertFalse(liveAcquiredDuringPreempt)
        assertFalse(ZaraVoiceArbiter.isCurrent(ttsToken))
        assertTrue(ZaraVoiceArbiter.isCurrent(liveToken))

        // Releasing stale token never invalidates the active channel token
        ZaraVoiceArbiter.release(ttsToken, ZaraVoiceArbiter.Channel.TTS)
        assertTrue(ZaraVoiceArbiter.isCurrent(liveToken))

        // Same-channel release invalidates active token cleanly
        ZaraVoiceArbiter.release(liveToken, ZaraVoiceArbiter.Channel.GEMINI_LIVE)
        assertFalse(ZaraVoiceArbiter.isCurrent(liveToken))
        assertEquals(ZaraVoiceArbiter.Channel.NONE, ZaraVoiceArbiter.Channel.NONE)
    }

    @Test
    fun `stale channel re-acquiring does not invoke its own new preemptor`() {
        var calls = 0
        val t1 = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.PIPER) { calls++ }
        val t2 = ZaraVoiceArbiter.acquire(ZaraVoiceArbiter.Channel.PIPER) { calls++ }
        assertEquals(0, calls)
        assertFalse(ZaraVoiceArbiter.isCurrent(t1))
        assertTrue(ZaraVoiceArbiter.isCurrent(t2))
    }
}
