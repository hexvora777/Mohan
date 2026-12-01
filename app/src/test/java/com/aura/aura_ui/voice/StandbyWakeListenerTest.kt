package com.aura.aura_ui.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StandbyWakeListenerTest {

    @Test
    fun `extractWakeCommand accepts ONLY Hey Zara and rejects other phrases or bare Zara`() {
        val m1 = StandbyWakeListener.extractWakeCommand("Hey Zara")
        assertNotNull(m1)
        assertNull(m1!!.trailingCommand)

        val m2 = StandbyWakeListener.extractWakeCommand("Hey Zara அம்மாவுக்கு கால் பண்ணு")
        assertNotNull(m2)
        assertEquals("அம்மாவுக்கு கால் பண்ணு", m2!!.trailingCommand)

        val m3 = StandbyWakeListener.extractWakeCommand("ஹே ஜாரா பேட்டரி எவ்வளவு")
        assertNotNull(m3)
        assertEquals("பேட்டரி எவ்வளவு", m3!!.trailingCommand)

        val phonetic = StandbyWakeListener.extractWakeCommand("Hey Sarah Amma ku call pannu")
        assertNotNull(phonetic)
        assertEquals("Amma ku call pannu", phonetic!!.trailingCommand)

        // Rejected: bare Zara or unrelated phrases
        assertNull(StandbyWakeListener.extractWakeCommand("Zara"))
        assertNull(StandbyWakeListener.extractWakeCommand("ஜாரா"))
        assertNull(StandbyWakeListener.extractWakeCommand("Okay Zara"))
        assertNull(StandbyWakeListener.extractWakeCommand("Hey AURA"))
        assertNull(StandbyWakeListener.extractWakeCommand("இன்னைக்கு சாப்பாடு என்ன"))
    }
}
