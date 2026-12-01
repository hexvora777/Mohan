package com.aura.aura_ui.zara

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
}
