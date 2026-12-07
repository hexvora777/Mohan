package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for ZaraSpeechAccuracyEngine:
 * verifies spoken contact ambiguity checks (preventing "Monisha" -> "Mohanraj" and
 * "Shanmugam" -> "Shanthosh" silent substitutions) and the Universal 26-op Action Contract
 * (OPEN != SEND, READ != REPLY, TYPE != SUBMIT, DOWNLOAD != OPEN_BROWSER).
 */
class ZaraSpeechAccuracyEngineTest {

    @Test
    fun `confusable spoken contact Mohanraj vs Monisha and Shanthosh vs Shanmugam triggers clarification`() {
        val monishaOnly = listOf("Monisha" to "+919000011111", "Amma" to "+919876543210")
        val monishaOut = ZaraSpeechAccuracyEngine.checkContactAmbiguity("Mohanraj", monishaOnly, tamil = true)
        assertTrue(monishaOut is ContactClarificationOutcome.ConfusableNeedsClarification)
        val monishaCandidates = (monishaOut as ContactClarificationOutcome.ConfusableNeedsClarification).candidates.map { it.first }
        assertTrue("Expected Monisha suggested: $monishaCandidates", monishaCandidates.contains("Monisha"))

        val shanmugamOnly = listOf("Shanmugam" to "+919000022222", "Appa" to "+919876543211")
        val shanOut = ZaraSpeechAccuracyEngine.checkContactAmbiguity("Shanthosh", shanmugamOnly, tamil = false)
        assertTrue(shanOut is ContactClarificationOutcome.ConfusableNeedsClarification)
        val shanCandidates = (shanOut as ContactClarificationOutcome.ConfusableNeedsClarification).candidates.map { it.first }
        assertTrue("Expected Shanmugam suggested: $shanCandidates", shanCandidates.contains("Shanmugam"))

        val exactOut = ZaraSpeechAccuracyEngine.checkContactAmbiguity("Amma", monishaOnly, tamil = true)
        assertTrue(exactOut is ContactClarificationOutcome.ExactMatch)
        assertEquals("Amma", (exactOut as ContactClarificationOutcome.ExactMatch).displayName)
    }

    @Test
    fun `action contract blocks SEND or SUBMIT when user requested TYPE-only OPEN or READ`() {
        val typeOnly = ZaraSpeechAccuracyEngine.classifyActionContract("Monisha-ku WhatsApp message type pannu, send pannadha")
        assertEquals(ZaraActionType.TYPE, typeOnly.actionType)
        assertTrue(typeOnly.prohibitsSubmit)
        assertNotNull(typeOnly.violationForTool("zara_whatsapp_send"))
        assertNotNull(typeOnly.violationForTool("zara_sms"))
        assertNotNull(typeOnly.violationForTool("tap", "Send"))
        assertNull(typeOnly.violationForTool("zara_whatsapp_open"))
        assertNull(typeOnly.violationForTool("type_text"))

        val openOnly = ZaraSpeechAccuracyEngine.classifyActionContract("Open Instagram")
        assertEquals(ZaraActionType.OPEN, openOnly.actionType)
        assertTrue(openOnly.readOnly)
        assertNotNull(openOnly.violationForTool("zara_whatsapp_send"))
        assertNotNull(openOnly.violationForTool("zara_call_contact"))
        assertNull(openOnly.violationForTool("zara_open_app"))

        val readOnly = ZaraSpeechAccuracyEngine.classifyActionContract("Monisha-ku vandha latest message padichu sollu")
        assertEquals(ZaraActionType.READ, readOnly.actionType)
        assertTrue(readOnly.readOnly)
        assertNotNull(readOnly.violationForTool("zara_whatsapp_send"))
        assertNotNull(readOnly.violationForTool("tap", "Send"))

        val openAndSend = ZaraSpeechAccuracyEngine.classifyActionContract("Open WhatsApp and send Hi to Amma")
        assertEquals(ZaraActionType.SEND, openAndSend.actionType)
        assertNull(openAndSend.violationForTool("zara_whatsapp_send"))

        val dl = ZaraSpeechAccuracyEngine.classifyActionContract("Chrome poi NEET previous year question papers download pannu")
        assertEquals(ZaraActionType.DOWNLOAD, dl.actionType)
    }
}
