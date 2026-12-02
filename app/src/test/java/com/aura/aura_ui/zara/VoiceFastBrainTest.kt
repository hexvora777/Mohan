package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFastBrainTest {

    @Test
    fun `pure conversational queries route to fast brain while app and phone tasks stay on AgentCore`() {
        assertTrue(VoiceFastBrain.isPureConversationalQuery("what is quantum computing"))
        assertTrue(VoiceFastBrain.isPureConversationalQuery("தமிழ் வரலாறு பற்றி சொல்லு"))
        assertTrue(VoiceFastBrain.isPureConversationalQuery("give me a creative dinner idea"))
        assertTrue(VoiceFastBrain.isPureConversationalQuery("Enakku oru nalla Tamil song suggest pannu."))
        assertTrue(VoiceFastBrain.isPureConversationalQuery("Hey Zara, naan sonnadhu purinjucha?"))

        assertFalse(VoiceFastBrain.isPureConversationalQuery("open chatgpt and search for kotlin flows"))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("அம்மாவுக்கு கால் பண்ணு"))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("youtube la ilayaraja song podu"))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("Enakku oru Tamil song suggest panni atha YouTube-la play pannu."))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("WhatsApp-la Amma-ku message anuppu."))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("set alarm for 6 am"))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("today weather eppadi irukkum"))
        assertFalse(VoiceFastBrain.isPureConversationalQuery("/help"))
    }

    @Test
    fun `sentence boundary splits cleanly after meaningful phrases and long clauses`() {
        val tamilPhrase = "வணக்கம் நண்பரே. நான் ஜாரா."
        val boundary = VoiceFastBrain.findSentenceBoundary(tamilPhrase)
        assertEquals('.', tamilPhrase[boundary])
        assertEquals(14, boundary)
        assertEquals(-1, VoiceFastBrain.findSentenceBoundary("நான்"))
        val longClause = "Artificial intelligence helps people work much faster on mobile phones, and voice makes it effortless"
        assertTrue(VoiceFastBrain.findSentenceBoundary(longClause) >= 65)
    }

    @Test
    fun `cleanForSpeech removes markdown symbols and non-Tamil Indic scripts in Tamil mode`() {
        val raw = "**வணக்கம்!** हिंदी `hello` తెలుగు"
        assertEquals("வணக்கம்! hello", VoiceFastBrain.cleanForSpeech(raw, tamilPrimary = true))
    }
}
