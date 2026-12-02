package com.aura.aura_ui.zara

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests covering the Global Natural Tamil + English Conversational Language Engine
 * and all 6 required Acceptance Tests across text & voice consistency.
 */
class ZaraLanguagePolicyTest {

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
    }

    @Test
    fun `language mode adapts accurately across Tamil, Tanglish, Mixed, and pure English inputs`() {
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX,
            ZaraLanguagePolicy.resolveReplyMode("Hey Zara, epdi irukka?", tamilConfigured = true),
        )
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX,
            ZaraLanguagePolicy.resolveReplyMode("இந்த feature எப்படி work ஆகுது?", tamilConfigured = true),
        )
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX,
            ZaraLanguagePolicy.resolveReplyMode("Enakku puriyala, simple-ah explain pannu.", tamilConfigured = true),
        )
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.ENGLISH,
            ZaraLanguagePolicy.resolveReplyMode("How does quantum computing work?", tamilConfigured = true),
        )
    }

    @Test
    fun `acceptance tests 1 to 6 classify and prepare natural Tamil-English conversational policy`() {
        // 1. "Hey Zara, epdi irukka?"
        val t1Greeting = ZaraTamilCommandEngine.tryGreetingOrThanks("epdi irukka", "epdi irukka", tamil = true)
        assertNotNull(t1Greeting)
        assertTrue(t1Greeting!!.contains("help") && t1Greeting.contains("எப்படி"))

        // 2. "Enakku oru nalla Tamil song suggest pannu."
        val t2 = VoiceIntelligenceEngine.analyze("Enakku oru nalla Tamil song suggest pannu.")
        assertEquals(ZaraIntent.RECOMMEND_MUSIC, t2.intent)
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX,
            ZaraLanguagePolicy.resolveReplyMode(t2.normalizedText, tamilConfigured = true),
        )

        // 3. "YouTube open panna mudiyuma?"
        val t3 = VoiceIntelligenceEngine.analyze("YouTube open panna mudiyuma?")
        assertEquals(ZaraIntent.OPEN_APPLICATION, t3.intent)
        assertEquals("YouTube", t3.targetApplication)

        // 4. "Indha feature epdi work aaguthu?"
        val t4 = VoiceIntelligenceEngine.analyze("Indha feature epdi work aaguthu?")
        assertEquals(ZaraIntent.QUESTION_ANSWER, t4.intent)
        assertTrue(ZaraLanguagePolicy.isExplanationRequest("Indha feature epdi work aaguthu?"))

        // 5. "Bluetooth off pannu."
        val t5 = VoiceIntelligenceEngine.analyze("Bluetooth off pannu.")
        assertEquals(ZaraIntent.BLUETOOTH_CONTROL, t5.intent)
        assertEquals("off", t5.subTasks[0].entities.settingAction)

        // 6. "Enakku puriyala, simple-ah explain pannu."
        val ctx = VoiceSessionContext(clockMs = { 10_000L })
        ctx.recordUserTurn("Indha feature epdi work aaguthu?")
        ctx.recordAssistantTurn("இந்த feature automatic-ஆ உங்கள் voice-ஐ detect பண்ணி answer பண்ணும்.")
        val t6 = VoiceIntelligenceEngine.analyze("Enakku puriyala, simple-ah explain pannu.", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.CONVERSATION, t6.intent)
        assertTrue(ZaraLanguagePolicy.isExplanationRequest(t6.normalizedText))
        val summary = VoiceTaskExecutor.buildContextSummaryForPrompt(ctx.snapshot())
        assertTrue(summary.contains("Last Zara reply"))
    }

    @Test
    fun `TTS locale detection handles both Tamil Unicode and Romanized Tanglish cleanly`() {
        assertTrue(ZaraLanguagePolicy.shouldUseTamilTts("Hey! எப்படி இருக்கீங்க?", userPrefersTamil = true))
        assertTrue(ZaraLanguagePolicy.shouldUseTamilTts("Sollunga, enna help venum?", userPrefersTamil = true))
        assertFalse(ZaraLanguagePolicy.shouldUseTamilTts("Sure, opening YouTube right away.", userPrefersTamil = true))
        assertFalse(ZaraLanguagePolicy.shouldUseTamilTts("Hello! How can I help you today?", userPrefersTamil = false))
    }

    @Test
    fun `cleanForTextAndVoice strips markdown and non-Tamil Indic scripts without altering English tech terms`() {
        val raw = "**ஒரு நல்ல song** suggest பண்றேன் `#Music` नमस्ते"
        val cleaned = ZaraLanguagePolicy.cleanForTextAndVoice(raw, disallowNonTamilIndic = true)
        assertFalse(cleaned.contains("*"))
        assertFalse(cleaned.contains("#"))
        assertFalse(cleaned.contains("नमस्ते"))
        assertTrue(cleaned.contains("ஒரு நல்ல song"))
        assertTrue(cleaned.contains("Music"))
    }

    @Test
    fun `resolveReplyMode respects tamilConfigured toggle and Tanglish markers`() {
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.ENGLISH,
            ZaraLanguagePolicy.resolveReplyMode("தமிழ்ல சொல்லுங்க", tamilConfigured = false),
        )
        assertEquals(
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX,
            ZaraLanguagePolicy.resolveReplyMode("Seri nandri machan", tamilConfigured = true),
        )
    }
}
