package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZaraTamilCommandEngineTest {

    @Test
    fun `creator identity responds with Mohanraj and Hexvora in Tamil and English`() {
        val ta1 = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("unna yaaru create pannanga", tamil = true)
        assertNotNull(ta1)
        assertTrue(ta1!!.contains("மோகன்ராஜ்"))
        assertTrue(ta1.contains("Hexvora"))

        val ta2 = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("உன்னை யாரு உருவாக்கினா", tamil = true)
        assertNotNull(ta2)
        assertTrue(ta2!!.contains("மோகன்ராஜ்"))

        val en = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("who created you", tamil = false)
        assertNotNull(en)
        assertTrue(en!!.contains("Mohanraj (Hexvora)"))
    }

    @Test
    fun `normal action verbs like call pannanga do not falsely trigger creator reply`() {
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("amma ku call pannanga", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("whatsapp open pannanga", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("battery evlo irukku", tamil = true))
    }

    @Test
    fun `morphe hallucination detector flags noise words unless user gave explicit open verb`() {
        assertTrue(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("morphe")))
        assertTrue(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("morph")))
        assertFalse(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("whatsapp")))
        assertFalse(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe open pannu"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("open morphe"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe திற"))
    }

    @Test
    fun `creator detailed bio includes full Mohanraj Pudukkottai Hexvora777 tribute`() {
        val bio = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("tell me details about mohanraj", tamil = true)
        assertNotNull(bio)
        assertTrue(bio!!.contains("THE CREATOR BEHIND ZARA AI"))
        assertTrue(bio.contains("Pudukkottai, Tamil Nadu, India"))
        assertTrue(bio.contains("@Hexvora777"))
        assertTrue(bio.contains("தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்."))
    }

    @Test
    fun `call target extraction handles Tamil suffixes and phone verbs cleanly`() {
        assertEquals("அம்மா", ZaraTamilCommandEngine.extractCallTargetCandidate("அம்மாவுக்கு கால் பண்ணு"))
        assertEquals("மோகன்", ZaraTamilCommandEngine.extractCallTargetCandidate("மோகனுக்கு போன் பண்ணு"))
        assertEquals("Amma", ZaraTamilCommandEngine.extractCallTargetCandidate("Amma ku call pannu"))
        assertEquals("Mohanraj", ZaraTamilCommandEngine.extractCallTargetCandidate("Mohanraj-ukku phone podu"))
    }

    @Test
    fun `tamil transliteration maps common contact names accurately`() {
        assertEquals("ravi", ZaraTamilCommandEngine.transliterateTamilToLatin("ரவி"))
        assertEquals("mokanraj", ZaraTamilCommandEngine.transliterateTamilToLatin("மோகன்ராஜ்"))
        assertEquals("arun", ZaraTamilCommandEngine.transliterateTamilToLatin("அருண்"))
    }

    @Test
    fun `instant offline time date and greeting handlers match cleanly`() {
        assertNotNull(ZaraTamilCommandEngine.tryTimeDateReply("இப்போ மணி என்ன", tamil = true))
        assertNotNull(ZaraTamilCommandEngine.tryTimeDateReply("today date what day is it", tamil = false))
        assertNull(ZaraTamilCommandEngine.tryTimeDateReply("set 7 am alarm", tamil = true))

        assertNotNull(ZaraTamilCommandEngine.tryGreetingOrThanks("வணக்கம்", "வணக்கம்", tamil = true))
        assertNotNull(ZaraTamilCommandEngine.tryGreetingOrThanks("நன்றி", "நன்றி", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryGreetingOrThanks("open chatgpt", "open chatgpt", tamil = true))
    }
}
