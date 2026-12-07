package com.aura.aura_ui.zara

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.media.AudioManager
import android.net.Uri
import android.provider.ContactsContract
import com.aura.aura_ui.agent.llm.OpenAiCompatProvider
import com.aura.aura_ui.agentcore.FallbackClient
import com.aura.aura_ui.agentcore.ResolvedModel
import com.aura.aura_ui.contacts.ContactResolver
import com.aura.aura_ui.contacts.ResolveResult
import com.aura.aura_ui.data.database.dao.AuraContactDao
import com.aura.aura_ui.data.database.entities.AuraContactEntity
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase1RepairVerificationTest {

    private val fakeContacts = mutableListOf(
        "Monisha" to "+919999900001",
        "Sarah" to "+919999900002",
        "Amma" to "+919876543210",
    )

    @Before
    fun setUp() {
        VoiceSessionContext.shared.clear()
        ZaraDiagnosticTracer.clearForTest()
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)

        ShadowContentResolver.registerProviderInternal(
            ContactsContract.AUTHORITY,
            object : ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor {
                    val cols = arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                    )
                    return MatrixCursor(cols).apply {
                        for ((name, num) in fakeContacts) {
                            addRow(arrayOf(name, num))
                        }
                    }
                }

                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
                override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            },
        )
    }

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
        ZaraDiagnosticTracer.clearForTest()
    }

    @Test
    fun `two-turn WhatsApp resolves Monisha sis first and asks ONLY missing message body then launches prefilled chat`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()

        // Turn 1: "ZARA WhatsApp open panni Monisha sis-ku message pannu."
        val u1 = VoiceIntelligenceEngine.analyze(
            originalTranscript = "ZARA WhatsApp open panni Monisha sis-ku message pannu.",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        val out1 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u1,
            isActiveConversation = true,
            source = "phase1_test",
        )
        assertTrue(out1.handled)
        assertFalse(out1.shouldDelegateToAgentCore)
        assertTrue("Expected reply mentioning Monisha: ${out1.replyText}", out1.replyText.contains("Monisha"))

        val pending = VoiceSessionContext.shared.snapshot().pendingClarification
        assertNotNull("Expected pendingClarification waiting for message body", pending)
        // Resolved recipient, only body needed => clarificationRequired = false
        assertFalse(pending!!.task.clarificationRequired)
        assertEquals("Monisha", pending.task.entities.contactName)
        assertNull("Should NOT open WhatsApp before message body is given", shadowOf(app).nextStartedActivity)

        // Turn 2: User supplies ONLY message body
        val u2 = VoiceIntelligenceEngine.analyze(
            originalTranscript = "Happy birthday!",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        val out2 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u2,
            isActiveConversation = true,
            source = "phase1_test",
        )
        assertTrue(out2.handled)
        assertNull("Pending clarification should clear after Turn 2", VoiceSessionContext.shared.snapshot().pendingClarification)

        val launched = shadowOf(app).nextStartedActivity
        assertNotNull("Expected WhatsApp pre-filled Activity intent", launched)
        assertEquals(Intent.ACTION_VIEW, launched!!.action)
        val data = launched.dataString.orEmpty()
        assertTrue("Expected Monisha's phone 919999900001 in $data", data.contains("phone=919999900001"))
        assertTrue("Expected encoded Happy birthday in $data", data.contains("Happy") && data.contains("birthday"))
    }

    @Test
    fun `unknown WhatsApp recipient clarification preserves pre-supplied message body across turns`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val u1 = VoiceIntelligenceEngine.analyze(
            originalTranscript = "WhatsApp Ramesh-ku Happy Diwali nu message pannu.",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        val out1 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u1,
            isActiveConversation = true,
            source = "phase1_test",
        )
        assertTrue(out1.handled)
        val pending = VoiceSessionContext.shared.snapshot().pendingClarification
        assertNotNull(pending)
        assertTrue(pending!!.task.clarificationRequired)
        assertEquals("Happy Diwali", pending.task.entities.messageContent)

        val u2 = VoiceIntelligenceEngine.analyze(
            originalTranscript = "+919876543210",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        val out2 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u2,
            isActiveConversation = true,
            source = "phase1_test",
        )
        assertTrue(out2.handled)
        assertNull(VoiceSessionContext.shared.snapshot().pendingClarification)

        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        val data = launched!!.dataString.orEmpty()
        assertTrue("Expected supplied phone 919876543210 in $data", data.contains("phone=919876543210"))
        assertTrue("Expected preserved Happy Diwali body in $data", data.contains("Happy") && data.contains("Diwali"))
    }

    @Test
    fun `increase volume by 20 percent raises current volume instead of setting absolute 20 percent`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(10)
        val startVol = (max * 0.6f).toInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, startVol, 0)

        val u = VoiceIntelligenceEngine.analyze("Increase volume by 20 percent")
        assertEquals(ZaraIntent.VOLUME_CONTROL, u.intent)
        val out = VoiceTaskExecutor.execute(app, u, isActiveConversation = true, source = "phase1_test")
        assertTrue(out.handled)
        val after = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        assertTrue("Expected volume > $startVol after +20%, was $after", after > startVol)
    }

    @Test
    fun `ContactResolver handles honorifics, ambiguity, and short prefixes accurately`() {
        val resolver = ContactResolver(mock(AuraContactDao::class.java))
        val monishaOnly = listOf(AuraContactEntity(contactId = "1", displayName = "Monisha", phoneNumbers = "[\"+919999900001\"]"))
        val res1 = resolver.resolveFromList("Monisha sis", monishaOnly)
        assertTrue(res1 is ResolveResult.AutoResolve)
        assertEquals("Monisha", (res1 as ResolveResult.AutoResolve).match.displayName)

        val ambiguousList = listOf(
            AuraContactEntity(contactId = "1", displayName = "Amma Home", phoneNumbers = "[\"+91111\"]"),
            AuraContactEntity(contactId = "2", displayName = "Amma Work", phoneNumbers = "[\"+91222\"]"),
        )
        val resAmb = resolver.resolveFromList("Amma", ambiguousList)
        assertTrue("Expected Disambiguate for tied prefix matches, got $resAmb", resAmb is ResolveResult.Disambiguate)

        val shortQuery = listOf(AuraContactEntity(contactId = "1", displayName = "Alexander", phoneNumbers = "[\"+91333\"]"))
        val resShort = resolver.resolveFromList("Al", shortQuery)
        assertTrue("2-char prefix must not auto-resolve Alexander, got $resShort", resShort !is ResolveResult.AutoResolve)
    }

    @Test
    fun `FallbackClient executeStreaming switches on pre-emission ProviderOutage`() = runBlocking {
        val model = OpenAiCompatProvider.modelFor("test-model")
        val testPrompt = prompt("t") { user("hi") }
        val failingMain = mock(LLMClient::class.java)
        val fallbackClient = mock(LLMClient::class.java)
        whenever(failingMain.executeStreaming(testPrompt, model, emptyList())).thenReturn(
            flow { throw RuntimeException("HTTP 503 Service Unavailable") },
        )
        whenever(fallbackClient.executeStreaming(testPrompt, model, emptyList())).thenReturn(
            flowOf(StreamFrame.TextDelta("Fallback answer"), StreamFrame.End("stop", ResponseMetaInfo.Empty)),
        )

        var switchReason: String? = null
        val fallbackResolved = ResolvedModel(
            model = model,
            client = fallbackClient,
            label = "Fallback / model",
            contextWindow = 8192,
            vision = false,
            params = LLMParams(),
        )
        val client = FallbackClient(failingMain, fallbackResolved) { reason ->
            switchReason = reason
        }
        val frames = client.executeStreaming(testPrompt, model, emptyList<ToolDescriptor>()).toList()
        val text = frames.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }
        assertEquals("Fallback answer", text)
        assertEquals("having a server error", switchReason)
    }

    @Test
    fun `echo guard preserves short clarification answers while filtering assistant verbatim echo`() {
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("Yes", "Should I call Amma?"))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("இல்ல", "அம்மாவுக்கு கால் பண்ணவா?"))
        assertTrue(
            VoiceSessionContext.isLikelyEchoContamination(
                "Opened pre-filled WhatsApp chat for Monisha",
                "Opened pre-filled WhatsApp chat for Monisha. Tap Send to confirm.",
            ),
        )
    }

    @Test
    fun `Gemini-only gateway disables non-Gemini fallback, hard-requires Gemini key for song recommend, and exposes unified tools`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val keyStore = com.aura.aura_ui.mcp.bridge.ProviderKeyStore(app)
        keyStore.setSelectedEndpointId(com.aura.aura_ui.agent.llm.LlmEndpointCatalog.GROQ_ID)
        assertEquals(com.aura.aura_ui.agent.llm.LlmEndpointCatalog.GEMINI_ID, keyStore.getSelectedEndpointId())

        keyStore.setKey(com.aura.aura_ui.agent.llm.LlmEndpointCatalog.GROQ_ID, "gsk_fake_ignored")
        keyStore.clearKey(com.aura.aura_ui.agent.llm.LlmEndpointCatalog.GEMINI_ID)
        val modelProvider = com.aura.aura_ui.agentcore.SavedSettingsModelProvider(app)
        assertNull(modelProvider.resolve(com.aura.aura_ui.agentcore.ModelRole.FALLBACK))
        assertNull(modelProvider.resolve(com.aura.aura_ui.agentcore.ModelRole.MAIN))

        val noKeySong = VoiceFastBrain.recommendSong(app, "Suggest a good Tamil song")
        assertTrue(noKeySong.isError)
        assertNull(noKeySong.songTitle)
        assertFalse(noKeySong.spokenReply.contains("Munbe Vaa", ignoreCase = true))

        val registeredNames = ZaraTamilCommandEngine.zaraTools(app).map { it.spec.name }.toSet()
        val requiredUnified = setOf(
            "zara_flashlight",
            "zara_volume",
            "zara_brightness",
            "zara_device_status",
            "zara_youtube_play",
            "zara_media_control",
            "zara_whatsapp_send",
            "zara_whatsapp_open",
            "zara_sms",
            "zara_call_contact",
            "zara_wifi",
            "zara_bluetooth",
            "zara_set_alarm",
            "zara_set_timer",
            "zara_open_app",
            "zara_open_settings",
            "zara_find_contacts",
            "zara_notifications_summary",
            "search_download_sources",
            "inspect_download_link",
            "start_file_download",
            "get_download_status",
            "list_downloaded_files",
            "open_downloaded_file",
            "cancel_download",
            "retry_download",
        )
        assertTrue(
            "Missing unified Gemini tools: ${requiredUnified - registeredNames}",
            registeredNames.containsAll(requiredUnified),
        )

        // AppFilesBridge must search Downloads cleanly without throwing Photos & media permission errors,
        // while still blocking arbitrary foreign content providers (contacts/SMS).
        val filesBridge = com.aura.aura_ui.mcp.bridge.AppFilesBridge(app)
        val docRes = runBlocking { filesBridge.findFiles("NEET", "document", 10) }
        assertEquals(com.aura.mcp.bridge.FileSearchResult.STATUS_OK, docRes.status)
        val deniedOpen = filesBridge.openFile("content://com.android.contacts/contacts/1")
        assertFalse(deniedOpen.success)

        // Call Assistant platform audit, persistent encrypted summary store, and Telecom manifest entries work cleanly
        val callCaps = com.aura.aura_ui.zara.call.CallAudioCapabilityProbe.inspect(app)
        assertFalse(
            "Standard user APK on Android 16 must not falsely report privileged CAPTURE_AUDIO_OUTPUT",
            callCaps.supportsTrueCellularUplinkInjection,
        )
        assertTrue(callCaps.limitationSummary.contains("Android"))

        com.aura.aura_ui.zara.call.ZaraCallConfigStore.update(app) {
            it.copy(
                callMode = com.aura.aura_ui.zara.call.CallHandlingMode.BOTH_ALL_INCOMING,
                adaptiveLanguage = true,
                answerDelaySeconds = 4,
                selectedVoiceId = "Charon",
            )
        }
        val reloadedCallCfg = com.aura.aura_ui.zara.call.ZaraCallConfigStore.get(app)
        assertEquals(com.aura.aura_ui.zara.call.CallHandlingMode.BOTH_ALL_INCOMING, reloadedCallCfg.callMode)
        assertEquals(4, reloadedCallCfg.answerDelaySeconds)
        assertEquals("Charon", reloadedCallCfg.selectedVoiceId)
        assertEquals("Charon", com.aura.aura_ui.agent.conversation.CompanionConfig(app).voice())

        com.aura.aura_ui.zara.call.ZaraCallHistoryStore.clearAllHistory(app)
        com.aura.aura_ui.zara.call.ZaraCallHistoryStore.saveRecord(
            app,
            com.aura.aura_ui.zara.call.CallSummaryRecord(
                callId = "test_call_1",
                callerName = "Monisha",
                callerNumberMasked = "***1111",
                callerIdentityConfidence = "Exact Contact Match",
                direction = "INCOMING",
                detectedLanguage = "Tamil",
                purpose = "Callback request",
                urgency = "Normal",
                summary = "Asked Mohan to call back in the evening. OTP 994422.",
                messageCaptured = "Call back in the evening",
                callbackRequested = "evening",
                aiHandlingStatus = "Handled by ZARA AI",
                audioPathMode = callCaps.audioPathMode.title,
                durationSeconds = 42,
                startedAtMs = 1_000L,
                endedAtMs = 43_000L,
            ),
            saveTranscript = false,
        )
        val savedHist = com.aura.aura_ui.zara.call.ZaraCallHistoryStore.list(app)
        assertEquals(1, savedHist.size)
        assertFalse(savedHist[0].summary.contains("994422"))
        com.aura.aura_ui.zara.call.ZaraCallHistoryStore.clearAllHistory(app)
        assertTrue(com.aura.aura_ui.zara.call.ZaraCallHistoryStore.list(app).isEmpty())

        // Default approvalMode allows direct owner-dictated sends without extra confirmation.
        assertEquals(
            com.aura.aura_ui.agentcore.ApprovalMode.HANDS_FREE,
            com.aura.aura_ui.agentcore.AgentCore.get(app).approvalMode,
        )

        // SystemPrompt & WhatsApp skill prioritize zara_whatsapp_send end-to-end and reserve propose_action for AI-suggested replies.
        val systemPrompt = com.aura.aura_ui.agentcore.SystemPrompt.build(profile = null, toolsetMenu = "")
        assertTrue(systemPrompt.contains("zara_whatsapp_send"))
        assertTrue(systemPrompt.contains("suggested_by_ai=true"))
        val waSkillFile = listOf(
            java.io.File("src/main/assets/skills/whatsapp-message.md"),
            java.io.File("app/src/main/assets/skills/whatsapp-message.md"),
        ).first { it.isFile }
        val waSkill = waSkillFile.readText()
        assertTrue(waSkill.contains("zara_whatsapp_send"))

        // Localized Tamil "அனுப்பு" WhatsApp Send button and SMS Send button are detected cleanly.
        val waMatch = ZaraTamilCommandEngine.evaluateWhatsAppSendUi(
            elements = listOf(
                com.aura.aura_ui.accessibility.UIElementData(
                    text = null,
                    contentDescription = "அனுப்பு",
                    bounds = com.aura.aura_ui.accessibility.BoundsData(950, 1800, 1060, 1910, 1005, 1855, 110, 110),
                    className = "android.widget.ImageButton",
                    isClickable = true,
                    isScrollable = false,
                    isEditable = false,
                    isEnabled = true,
                    isFocused = false,
                    actions = listOf("click"),
                    packageName = "com.whatsapp",
                    viewId = null,
                ),
            ),
            expectedRecipient = "Amma",
            expectedPhoneDigits = "9876543210",
            screenHeightPx = 2400,
        )
        assertNotNull(waMatch.sendButton)

        val smsSend = ZaraTamilCommandEngine.evaluateSmsSendUi(
            elements = listOf(
                com.aura.aura_ui.accessibility.UIElementData(
                    text = null,
                    contentDescription = "Attach",
                    bounds = com.aura.aura_ui.accessibility.BoundsData(40, 1800, 140, 1900, 90, 1850, 100, 100),
                    className = "android.widget.ImageButton",
                    isClickable = true,
                    isScrollable = false,
                    isEditable = false,
                    isEnabled = true,
                    isFocused = false,
                    actions = listOf("click"),
                    packageName = "com.google.android.apps.messaging",
                    viewId = "com.google.android.apps.messaging:id/attach",
                ),
                com.aura.aura_ui.accessibility.UIElementData(
                    text = "SMS",
                    contentDescription = "Send SMS",
                    bounds = com.aura.aura_ui.accessibility.BoundsData(940, 1800, 1060, 1900, 1000, 1850, 120, 100),
                    className = "android.widget.ImageButton",
                    isClickable = true,
                    isScrollable = false,
                    isEditable = false,
                    isEnabled = true,
                    isFocused = false,
                    actions = listOf("click"),
                    packageName = "com.google.android.apps.messaging",
                    viewId = "com.google.android.apps.messaging:id/send_message_button_icon",
                ),
            ),
            screenHeightPx = 2400,
        )
        assertNotNull(smsSend)
        assertEquals("Send SMS", smsSend?.contentDescription)
    }
}
