package com.aura.aura_ui.zara.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests for ZARA AI Call Assistant core logic:
 * covers incoming policy decisions (BOTH mode, contact exclusions, emergency bypass, role/perm gates),
 * all 20 session states, all 11 caller purposes, multilingual detection & mid-call language switching,
 * anti-fraud / OTP redaction, prompt transparency, and human takeover command disambiguation.
 */
class ZaraCallAssistantTest {

    @Test
    fun `state machine and call purpose enums cover every required lifecycle and classification`() {
        assertEquals(20, CallSessionState.entries.size)
        assertEquals(11, CallPurpose.entries.size)
        assertTrue(CallSessionState.HUMAN_TAKEOVER in CallSessionState.entries)
        assertTrue(CallSessionState.CALLER_INTERRUPTION in CallSessionState.entries)
        assertTrue(CallPurpose.SPAM_OR_SUSPECTED_FRAUD in CallPurpose.entries)
    }

    @Test
    fun `emergency numbers contact exclusions and disabled state always block AI auto-answer`() {
        val enabledCfg = ZaraCallConfig(
            enabled = true,
            callMode = CallHandlingMode.BOTH_ALL_INCOMING,
            excludedContacts = setOf("Amma", "9876543210"),
        )

        // Emergency always bypasses AI
        val emerg = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg,
            callerNumber = "112",
            callerName = "Emergency",
            callerKnown = false,
            isEmergency = ZaraCallPolicyLogic.isEmergencyNumberOrProperty("112", false),
            hasRequiredControlAndAudioPerms = true,
        )
        assertFalse(emerg.allowAiAnswer)
        assertEquals("emergency_call_excluded", emerg.reason)

        // Excluded contact by display name or normalized +91 phone bypasses AI even in BOTH mode
        val exclNum = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg,
            callerNumber = "+91 98765-43210",
            callerName = "Ravi",
            callerKnown = true,
            isEmergency = false,
            hasRequiredControlAndAudioPerms = true,
        )
        assertFalse(exclNum.allowAiAnswer)
        assertEquals("contact_excluded_by_owner", exclNum.reason)

        // Missing phone role / permissions blocks auto-answer cleanly
        val noPerms = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg,
            callerNumber = "+919000011111",
            callerName = "Monisha",
            callerKnown = true,
            isEmergency = false,
            hasRequiredControlAndAudioPerms = false,
        )
        assertFalse(noPerms.allowAiAnswer)
        assertEquals("missing_role_or_permissions", noPerms.reason)

        // Normal incoming call with BOTH mode + perms approves AI answer with configured delay
        val allowedKnown = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg,
            callerNumber = "+919000011111",
            callerName = "Monisha",
            callerKnown = true,
            isEmergency = false,
            hasRequiredControlAndAudioPerms = true,
        )
        assertTrue(allowedKnown.allowAiAnswer)
        assertEquals(5, allowedKnown.answerDelaySeconds)

        val allowedUnknown = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg,
            callerNumber = "+918888877777",
            callerName = "Delivery",
            callerKnown = false,
            isEmergency = false,
            hasRequiredControlAndAudioPerms = true,
        )
        assertTrue(allowedUnknown.allowAiAnswer)

        // Disabled for current call or temporarily paused blocks immediately
        val tempOff = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = enabledCfg.copy(temporarilyDisabled = true),
            callerNumber = "+919000011111",
            callerName = "Monisha",
            callerKnown = true,
            isEmergency = false,
            hasRequiredControlAndAudioPerms = true,
        )
        assertFalse(tempOff.allowAiAnswer)
    }

    @Test
    fun `adaptive multilingual detection supports Tamil Tanglish English Hindi Malayalam Kannada Telugu and mid-call switch`() {
        val tanglish = ZaraCallPolicyLogic.detectCallerLanguage("Hello, Mohan irukkaara?", "English")
        assertEquals("Tanglish", tanglish)

        val followUpShort = ZaraCallPolicyLogic.detectCallerLanguage("Okay", tanglish)
        assertEquals("Tanglish", followUpShort)

        val pureTamil = ZaraCallPolicyLogic.detectCallerLanguage("வணக்கம், நாளை காலை பேசலாமா?", tanglish)
        assertEquals("Tamil", pureTamil)

        val switchEnglish = ZaraCallPolicyLogic.detectCallerLanguage("Please ask him to send the project invoice today.", pureTamil)
        assertEquals("English", switchEnglish)

        val switchHindi = ZaraCallPolicyLogic.detectCallerLanguage("नमस्ते, कृपया मुझे शाम को कॉल करें", switchEnglish)
        assertEquals("Hindi", switchHindi)

        assertEquals("Malayalam", ZaraCallPolicyLogic.detectCallerLanguage("ഹലോ, മോഹൻ ഉണ്ടോ?", "English"))
        assertEquals("Kannada", ZaraCallPolicyLogic.detectCallerLanguage("ನಮಸ್ಕಾರ, ಮೋಹನ್ ಇದ್ದಾರಾ?", "English"))
        assertEquals("Telugu", ZaraCallPolicyLogic.detectCallerLanguage("నమస్కారం, మోహన్ ఉన్నారా?", "English"))
    }

    @Test
    fun `call purpose fraud protection redaction and transparent prompt enforce security rules`() {
        assertEquals(
            CallPurpose.SPAM_OR_SUSPECTED_FRAUD,
            ZaraCallPolicyLogic.classifyCallPurpose("Your KYC is blocked, tell me your OTP 482910 now", false),
        )
        assertEquals(
            CallPurpose.DELIVERY,
            ZaraCallPolicyLogic.classifyCallPurpose("Sir Amazon parcel delivery at main gate", false),
        )
        assertEquals(
            CallPurpose.CALLBACK_REQUEST,
            ZaraCallPolicyLogic.classifyCallPurpose("Avanukku naan evening call panren nu sollunga", true),
        )

        val redacted = ZaraCallPolicyLogic.redactSensitiveCallText("My OTP is 482910 and PIN 9981")
        assertFalse(redacted.contains("482910"))
        assertFalse(redacted.contains("9981"))

        val greetingTa = ZaraCallPolicyLogic.buildInitialGreeting("Mohan", "Tamil", includeIntro = true)
        assertTrue(greetingTa.contains("ZARA") && greetingTa.contains("AI"))

        val prompt = ZaraCallPolicyLogic.buildCallSystemPrompt(
            ownerName = "Mohan",
            approvedNotes = "In a meeting until 5 PM",
            language = "Tanglish",
            purposeHint = CallPurpose.SPAM_OR_SUSPECTED_FRAUD,
            config = ZaraCallConfig(),
        )
        assertTrue(prompt.contains("Never pretend to be human"))
        assertTrue(prompt.contains("NEVER invent"))
        assertTrue(prompt.contains("OTP"))
    }

    @Test
    fun `human takeover phrases trigger accurately while ambiguous caller speech does not`() {
        assertTrue(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("ZARA, naan pesuren."))
        assertTrue(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("Stop AI call"))
        assertTrue(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("Give me the call please"))
        assertTrue(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("நான் பேசுகிறேன்"))

        // Caller saying "naan evening pesuren" MUST NOT falsely pause AI / switch call mode!
        assertFalse(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("Naan evening pesuren"))
        assertFalse(ZaraCallPolicyLogic.isOwnerTakeoverPhrase("Please tell him I will call tomorrow"))
    }

    @Test
    fun `gemini live voice catalog model discovery and direct conversation wire support male and female voices`() {
        // Selected male & female Gemini Live voices normalize cleanly without invalid hardcoding
        assertEquals("Charon", com.aura.aura_ui.voice.GeminiVoiceCatalog.normalize("charon"))
        assertEquals("Male", com.aura.aura_ui.voice.GeminiVoiceCatalog.byName("Charon").gender)
        assertEquals("Female", com.aura.aura_ui.voice.GeminiVoiceCatalog.byName("Achird").gender)
        assertTrue(com.aura.aura_ui.voice.GeminiVoiceCatalog.isSupported("Fenrir"))
        assertEquals(30, com.aura.aura_ui.voice.GeminiVoiceCatalog.all.size)

        // Dynamic model inspection selects supported Live / Native Audio model cleanly
        val liveModel = com.aura.aura_ui.agent.conversation.LiveModelResolver.pickLiveModel(
            listOf("models/gemini-2.5-flash", "models/gemini-3.8-live"),
        )
        assertEquals("models/gemini-3.8-live", liveModel)
        val fallbackNative = com.aura.aura_ui.agent.conversation.LiveModelResolver.pickLiveModel(
            listOf("models/gemini-2.5-flash-native-audio-preview"),
        )
        assertEquals("models/gemini-2.5-flash-native-audio-preview", fallbackNative)

        // Direct adaptive Live system instruction allows Tamil/English/Hindi/etc without SAY-only blocking
        val livePrompt = ZaraCallPolicyLogic.buildCallLiveSystemInstruction(
            ownerName = "Mohan",
            approvedNotes = "Callback after 6 PM",
            initialLanguage = "Tamil",
            adaptiveLanguage = true,
            includeIntro = true,
        )
        assertTrue(livePrompt.contains("Tamil"))
        assertTrue(livePrompt.contains("English"))
        assertTrue(livePrompt.contains("Hindi"))
        assertTrue(livePrompt.contains(ZaraCallPolicyLogic.END_CALL_TAG))

        val setupJson = com.aura.aura_ui.voice.live.LiveWire.setup(
            com.aura.aura_ui.voice.live.LiveWire.Setup(
                voice = "Charon",
                systemInstruction = livePrompt,
                model = "models/gemini-3.8-live",
            ),
        )
        assertTrue(setupJson.contains("Charon"))
        assertTrue(setupJson.contains("models/gemini-3.8-live"))

        val directTurn = com.aura.aura_ui.voice.live.LiveWire.promptTurn("Greet caller")
        assertTrue(directTurn.contains("Greet caller"))
        assertFalse(directTurn.contains(com.aura.aura_ui.voice.live.LiveWire.SAY_PREFIX))
    }
}
