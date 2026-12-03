package com.aura.aura_ui.zara

import com.aura.aura_ui.accessibility.BoundsData
import com.aura.aura_ui.accessibility.UIElementData
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.voice.VoiceLoop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 1.4 Mandatory Architecture & Stability Contract Suite:
 * 1. Exclusive Gemini-Only resolution (zero Groq/OpenAI/other reasoning fallbacks).
 * 2. Gemini-First gateway routing (no local regex bypass skipping Gemini).
 * 3. Accessibility WhatsApp recipient verification, Send button detection & post-send check.
 * 4. Strict Payment / UPI PIN / OTP / banking notification privacy protection.
 * 5. YouTube playback states & 12-state VoiceSessionState lifecycle contracts.
 */
class GeminiFirstArchitectureTest {

    @Test
    fun `BrainChat resolves strictly Gemini and refuses Groq or OpenAI only configurations`() {
        val onlyGroq = BrainChat.resolveEndpointSpec(
            selectedId = LlmEndpointCatalog.GROQ_ID,
            endpoints = LlmEndpointCatalog.BUILTINS,
            keyFor = { id -> if (id == LlmEndpointCatalog.GROQ_ID) "gsk_fakegroqkey" else null },
            modelFor = { null },
        )
        assertNull("Groq key alone must NOT be resolved in Gemini-only mode", onlyGroq)

        val onlyOpenAi = BrainChat.resolveEndpointSpec(
            selectedId = LlmEndpointCatalog.OPENAI_ID,
            endpoints = LlmEndpointCatalog.BUILTINS,
            keyFor = { id -> if (id == LlmEndpointCatalog.OPENAI_ID) "sk-fakeopenaikey" else null },
            modelFor = { null },
        )
        assertNull("OpenAI key alone must NOT be resolved in Gemini-only mode", onlyOpenAi)

        val withGemini = BrainChat.resolveEndpointSpec(
            selectedId = LlmEndpointCatalog.GROQ_ID,
            endpoints = LlmEndpointCatalog.BUILTINS,
            keyFor = { id ->
                when (id) {
                    LlmEndpointCatalog.GROQ_ID -> "gsk_ignored"
                    LlmEndpointCatalog.GEMINI_ID -> "AIzaFakeGeminiKeyForTest1234567"
                    else -> null
                }
            },
            modelFor = { null },
        )
        assertNotNull(withGemini)
        assertEquals(LlmEndpointCatalog.GEMINI_ID, withGemini!!.endpoint.id)
    }

    @Test
    fun `ZaraUnifiedRouter routes all device actions and QnA through Gemini and refuses unconfigured runs`() {
        VoiceSessionContext.shared.clear()
        val snap = VoiceSessionContext.shared.snapshot()
        val devicePrompts = listOf(
            "Turn on flashlight",
            "WiFi off pannu",
            "Increase brightness to 80 percent",
            "Amma-ku WhatsApp-la Hi nu message anuppu",
            "Enakku oru nalla Tamil song suggest pannu",
            "What is the capital of Japan?",
        )

        for (prompt in devicePrompts) {
            val geminiDecision = ZaraUnifiedRouter.planTurn(
                rawInput = prompt,
                contextSnapshot = snap,
                tamilConfigured = true,
                directCommandsEnabled = true,
                hasBrainConfigured = true,
            )
            assertEquals(
                "Prompt '$prompt' must route to GEMINI_AGENT_GATEWAY",
                ZaraUnifiedRouter.RouteLane.GEMINI_AGENT_GATEWAY,
                geminiDecision.lane,
            )

            val offlineDecision = ZaraUnifiedRouter.planTurn(
                rawInput = prompt,
                contextSnapshot = snap,
                tamilConfigured = true,
                directCommandsEnabled = true,
                hasBrainConfigured = false,
            )
            assertEquals(
                "Prompt '$prompt' without Gemini must NOT bypass locally",
                ZaraUnifiedRouter.RouteLane.GEMINI_UNAVAILABLE,
                offlineDecision.lane,
            )
        }

        val chatStream = ZaraUnifiedRouter.planTurn(
            rawInput = "Hey Zara vanakkam",
            contextSnapshot = snap,
            tamilConfigured = true,
            directCommandsEnabled = true,
            hasBrainConfigured = true,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_CONVERSATION_STREAM, chatStream.lane)
    }

    @Test
    fun `SecretPatterns and notification firewall block OTPs, UPI PINs, MPINs, CVVs, and banking apps before Gemini`() {
        assertTrue(SecretPatterns.containsSecret("My UPI PIN is 4321"))
        assertTrue(SecretPatterns.containsSecret("mpin 5678"))
        assertTrue(SecretPatterns.containsSecret("Your OTP is 483920 for txn"))
        assertTrue(SecretPatterns.containsSecret("483920 is your one-time password"))
        assertTrue(SecretPatterns.containsSecret("netbanking password is Pass!99"))

        val redacted = SecretPatterns.redact("Hi, my UPI PIN is 4321 and OTP is 483920")
        assertFalse(redacted.contains("4321"))
        assertFalse(redacted.contains("483920"))

        val (blockedInput, refusal) = ZaraUnifiedRouter.screenInputBeforeGemini("Google Pay open pannu", tamil = false)
        assertEquals("", blockedInput)
        assertNotNull("Banking/payment automation request must be blocked before Gemini", refusal)

        val (safeRedacted, noRefusal) = ZaraUnifiedRouter.screenInputBeforeGemini("Read message my OTP is 918273", tamil = false)
        assertNull(noRefusal)
        assertFalse("OTP must be redacted before reaching Gemini", safeRedacted.contains("918273"))

        assertTrue(ZaraTamilCommandEngine.containsFinancialOrSecretNotification("HDFC Bank", "Rs 5000 debited", "OTP 483920"))
        assertTrue(ZaraTamilCommandEngine.containsFinancialOrSecretNotification("PhonePe", "UPI PIN alert", "Enter MPIN 1234"))
        assertFalse(ZaraTamilCommandEngine.containsFinancialOrSecretNotification("WhatsApp", "Amma", "Veetuku vaanga"))
    }

    @Test
    fun `WhatsApp Accessibility evaluator verifies header, detects wrong chat, finds Send, and confirms sent bubble`() {
        val ammaHeader = node(text = "Amma", top = 120, bottom = 190, viewId = "com.whatsapp:id/conversation_contact_name")
        val micBtn = node(desc = "Voice message", top = 1950, bottom = 2070, clickable = true, viewId = "com.whatsapp:id/voice_note_btn")
        val sendBtn = node(desc = "Send", top = 1950, bottom = 2070, clickable = true, viewId = "com.whatsapp:id/send")

        val match = ZaraTamilCommandEngine.evaluateWhatsAppSendUi(
            elements = listOf(ammaHeader, micBtn, sendBtn),
            expectedRecipient = "Amma",
            expectedPhoneDigits = "919876543210",
            screenHeightPx = 2400,
        )
        assertTrue(match.recipientConfirmed)
        assertFalse(match.wrongChatDetected)
        assertEquals(sendBtn, match.sendButton)

        // Wrong chat guard must abort before Send tap
        val wrongHeader = node(text = "Unknown Stranger", top = 120, bottom = 190, viewId = "com.whatsapp:id/conversation_contact_name")
        val wrongMatch = ZaraTamilCommandEngine.evaluateWhatsAppSendUi(
            elements = listOf(wrongHeader, sendBtn),
            expectedRecipient = "Amma",
            expectedPhoneDigits = "919876543210",
            screenHeightPx = 2400,
        )
        assertFalse(wrongMatch.recipientConfirmed)
        assertTrue(wrongMatch.wrongChatDetected)

        // Post-tap sent bubble & cleared composer verification
        val clearedComposer = node(text = "Message", top = 1950, bottom = 2070, viewId = "com.whatsapp:id/entry")
        val bubble = node(text = "Happy birthday Amma", top = 1600, bottom = 1700, viewId = "com.whatsapp:id/message_text")
        assertTrue(ZaraTamilCommandEngine.verifyWhatsAppSentAfterTap(listOf(clearedComposer, bubble), "Happy birthday Amma"))
        val dirtyComposer = node(text = "Happy birthday Amma", top = 1950, bottom = 2070, viewId = "com.whatsapp:id/entry")
        assertFalse(ZaraTamilCommandEngine.verifyWhatsAppSentAfterTap(listOf(dirtyComposer), "Happy birthday Amma"))
    }

    @Test
    fun `Voice 12-state lifecycle and YouTube verification status sets match Phase 1_4 specification`() {
        val voiceStates = VoiceLoop.VoiceSessionState.entries.map { it.name }.toSet()
        val expectedStates = setOf(
            "IDLE",
            "WAKE_DETECTED",
            "LISTENING",
            "PROCESSING",
            "GEMINI_REASONING",
            "PLANNING",
            "EXECUTING",
            "VERIFYING",
            "SPEAKING",
            "INTERRUPTED",
            "RECONNECTING",
            "ERROR",
        )
        assertEquals(expectedStates, voiceStates)

        val playbackStates = ZaraVideoPlaybackEngine.PlaybackStatus.entries.map { it.name }.toSet()
        assertTrue(
            setOf("PLAYING", "PAUSED", "SELECTED", "OPENED", "SEARCHED", "SEARCH_ONLY", "FAILED")
                .all { it in playbackStates },
        )
    }

    private fun node(
        text: String? = null,
        desc: String? = null,
        top: Int,
        bottom: Int,
        clickable: Boolean = false,
        viewId: String? = null,
    ) = UIElementData(
        text = text,
        contentDescription = desc,
        bounds = BoundsData(900, top, 1020, bottom, 960, (top + bottom) / 2, 120, bottom - top),
        className = "android.view.View",
        isClickable = clickable,
        isScrollable = false,
        isEditable = false,
        isEnabled = true,
        isFocused = false,
        actions = emptyList(),
        packageName = "com.whatsapp",
        viewId = viewId,
        isCheckable = false,
        isChecked = false,
    )
}
