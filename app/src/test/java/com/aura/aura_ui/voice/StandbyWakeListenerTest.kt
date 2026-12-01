package com.aura.aura_ui.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StandbyWakeListenerTest {

    @Test
    fun `extractWakeCommand detects Hey Zara and Okay Zara with optional trailing command`() {
        val m1 = StandbyWakeListener.extractWakeCommand("Hey Zara")
        assertNotNull(m1)
        assertNull(m1!!.trailingCommand)

        val m2 = StandbyWakeListener.extractWakeCommand("Okay Zara அம்மாவுக்கு கால் பண்ணு")
        assertNotNull(m2)
        assertEquals("அம்மாவுக்கு கால் பண்ணு", m2!!.trailingCommand)

        val m3 = StandbyWakeListener.extractWakeCommand("ஹே ஜாரா பேட்டரி எவ்வளவு")
        assertNotNull(m3)
        assertEquals("பேட்டரி எவ்வளவு", m3!!.trailingCommand)

        val m4 = StandbyWakeListener.extractWakeCommand("ஜாரா")
        assertNotNull(m4)
        assertNull(m4!!.trailingCommand)

        assertNull(StandbyWakeListener.extractWakeCommand("இன்னைக்கு சாப்பாடு என்ன"))
        assertNull(StandbyWakeListener.extractWakeCommand("random background talk"))
    }
}
