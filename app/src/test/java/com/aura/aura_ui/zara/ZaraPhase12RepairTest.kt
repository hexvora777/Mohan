package com.aura.aura_ui.zara

import com.aura.aura_ui.accessibility.BoundsData
import com.aura.aura_ui.accessibility.UIElementData
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.voice.StandbyWakeListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Comprehensive Phase 1.2 end-to-end regression suite covering Scenarios A through H:
 * WhatsApp/SMS body extraction, contact aliases, YouTube playback & song memory,
 * sequential Wi-Fi/Bluetooth/Torch verification & UI deferral, Tamil anaphora replay,
 * BYOK Gemini fallback resolution, unified routing, and standby/active wake normalization.
 */
class ZaraPhase12RepairTest {

    @Before
    fun setUp() {
        VoiceSessionContext.shared.clear()
    }

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
    }

    // ─── Scenario A: Multi-step WhatsApp + quoted Tanglish body ──────────────

    @Test
    fun scenarioA_whatsAppWithFollowupQuoteSentence_parsesSingleTaskWithCleanBody() {
        val input = "ZARA WhatsApp open panni Monisha sis-ku message anuppu. Happy birthday nu."
        val u = VoiceIntelligenceEngine.analyze(input, input, VoiceSessionContext.shared.snapshot())

        assertEquals(1, u.subTasks.size)
        val task = u.subTasks.first()
        assertEquals(ZaraIntent.WHATSAPP_MESSAGE, task.intent)
        assertEquals("Monisha sis", task.entities.contactName)
        assertEquals("Happy birthday", task.entities.messageContent)
        assertFalse(task.clarificationRequired)
    }

    @Test
    fun scenarioA_clarifiedQuoteReply_stripsTrailingQuoteParticles() {
        assertEquals("Happy birthday", VoiceTaskExecutor.stripTrailingQuoteParticle("Happy birthday nu."))
        assertEquals("Naan vandhuten", VoiceTaskExecutor.stripTrailingQuoteParticle("Naan vandhuten endru."))
        assertEquals("நாளைக்கு வர்றேன்", VoiceTaskExecutor.stripTrailingQuoteParticle("நாளைக்கு வர்றேன் னு."))
    }

    // ─── Scenario B: Direct SMS / Tamil message extraction + contact aliases ─

    @Test
    fun scenarioB_smsColonCommand_preservesExactMessageBodyWithoutCommandLeak() {
        val input = "Amma-ku SMS anuppu: naan veetukku vandhuttu irukken."
        val u = VoiceIntelligenceEngine.analyze(input, input, VoiceSessionContext.shared.snapshot())

        assertEquals(ZaraIntent.SMS_MESSAGE, u.intent)
        val ent = u.subTasks.first().entities
        assertEquals("Amma", ent.contactName)
        assertEquals("naan veetukku vandhuttu irukken", ent.messageContent)
        assertFalse(ent.messageContent!!.contains("anuppu", ignoreCase = true))
    }

    @Test
    fun scenarioB_tamilMessageFollowupSentence_extractsBodyWithoutVerbLeak() {
        val input = "அம்மாவுக்கு மெசேஜ் அனுப்பு. நான் வீட்டுக்கு வந்துட்டேன்னு"
        val u = VoiceIntelligenceEngine.analyze(input, input, VoiceSessionContext.shared.snapshot())

        assertEquals(ZaraIntent.SMS_MESSAGE, u.intent)
        val ent = u.subTasks.first().entities
        assertNotNull(ent.contactName)
        assertTrue(ent.messageContent.orEmpty().contains("வீட்டுக்கு"))
        assertFalse(ent.messageContent.orEmpty().contains("அனுப்பு"))
    }

    @Test
    fun scenarioB_contactSearchAliases_expandRelationAndRelationshipSuffixes() {
        val sisAliases = ZaraTamilCommandEngine.contactSearchAliases("Monisha sis")
        assertTrue(sisAliases.contains("Monisha"))

        val ammaAliases = ZaraTamilCommandEngine.contactSearchAliases("அம்மா")
        assertTrue(ammaAliases.any { it.equals("Amma", ignoreCase = true) })
        assertTrue(ammaAliases.any { it.equals("Mom", ignoreCase = true) })
    }

    // ─── Scenario C: Song recommendation memory & truthful playback states ───

    @Test
    fun scenarioC_songTitleExtraction_handlesUnquotedAndRejectsNonSongProse() {
        assertEquals(
            "Kaathalae Kaathalae Govind Vasantha",
            VoiceSessionContext.extractRecommendedSongTitle("Try listening to Kaathalae Kaathalae by Govind Vasantha."),
        )
        assertEquals(
            "Munbe Vaa",
            VoiceSessionContext.extractRecommendedSongTitle("I'd suggest 'Munbe Vaa' from Sillunu Oru Kaadhal."),
        )
        assertNull(
            VoiceSessionContext.extractRecommendedSongTitle("I enjoy listening to relaxing music in the evening."),
        )
    }

    @Test
    fun scenarioC_youtubeFollowupPronoun_resolvesRecommendedSongFromContext() {
        VoiceSessionContext.shared.recordUserTurn("Recommend a Tamil melody", "RECOMMEND_MUSIC")
        VoiceSessionContext.shared.recordAssistantTurn(
            text = "Listen to Kaathalae Kaathalae by Govind Vasantha.",
            recommendedSong = "Kaathalae Kaathalae",
        )
        val u = VoiceIntelligenceEngine.analyze(
            originalTranscript = "Athaye YouTube-la play pannu.",
            finalTranscript = "Athaye YouTube-la play pannu.",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        assertEquals(ZaraIntent.YOUTUBE_PLAY, u.intent)
        assertEquals("Kaathalae Kaathalae", u.subTasks.first().entities.searchQuery)
    }

    @Test
    fun scenarioC_videoPlaybackEvidence_distinguishesOpenedFromSearchOnlyAndPlaying() {
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.SEARCH_ONLY,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = false,
                uiPlayerActive = false,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
                videoOpened = false,
            ),
        )
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.OPENED,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = false,
                uiPlayerActive = false,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
                videoOpened = true,
            ),
        )
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = true,
                isMusicActive = true,
                uiPlayerActive = true,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
                videoOpened = true,
            ),
        )
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.FAILED,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = false,
                uiPlayerActive = false,
                foregroundMatchesPlayer = false,
                searchOrUiOpened = false,
                videoOpened = false,
            ),
        )
    }

    // ─── Scenario D: Phone call & execution contract states ──────────────────

    @Test
    fun scenarioD_callCommandAndExecutionContract_preserveTruthfulStatuses() {
        val u = VoiceIntelligenceEngine.analyze("Mohan-ku call pannu.", "Mohan-ku call pannu.")
        assertEquals(ZaraIntent.PHONE_CALL, u.intent)
        assertEquals("Mohan", u.subTasks.first().entities.contactName)

        assertEquals(
            ExecutionStatus.OPENED,
            ZaraExecutionContract.aggregateStatus(
                listOf(
                    VerifiedStepResult(
                        actionId = "PHONE_CALL_0",
                        requestedOperation = "Mohan-ku call pannu",
                        selectedTool = "zara_call",
                        status = ExecutionStatus.OPENED,
                        actualResult = "Dialer opened",
                        verificationStatus = "dialer_opened_user_confirm_required",
                        userInteractionRequired = true,
                    ),
                ),
            ),
        )
        assertEquals(
            ExecutionStatus.PREFILLED,
            ZaraExecutionContract.aggregateStatus(
                listOf(
                    VerifiedStepResult(
                        actionId = "WHATSAPP_0",
                        requestedOperation = "WhatsApp",
                        selectedTool = "zara_whatsapp",
                        status = ExecutionStatus.PREFILLED,
                        actualResult = "Composer opened",
                        verificationStatus = "whatsapp_composer_prefilled_user_send_required",
                        userInteractionRequired = true,
                    ),
                ),
            ),
        )
    }

    // ─── Scenario E: Sequential Wi-Fi + Bluetooth + Torch without UI overwrite ─

    @Test
    fun scenarioE_multiHardwareCommand_partitionsUiPanelAwayFromTorchAndAggregatesPartiallyCompleted() {
        val input = "WiFi off pannu, Bluetooth on pannu, torch on pannu."
        val u = VoiceIntelligenceEngine.analyze(input, input, VoiceSessionContext.shared.snapshot())

        assertEquals(3, u.subTasks.size)
        assertEquals(ZaraIntent.WIFI_CONTROL, u.subTasks[0].intent)
        assertEquals("off", u.subTasks[0].entities.settingAction)
        assertEquals(ZaraIntent.BLUETOOTH_CONTROL, u.subTasks[1].intent)
        assertEquals("on", u.subTasks[1].entities.settingAction)
        assertEquals(ZaraIntent.FLASHLIGHT_CONTROL, u.subTasks[2].intent)
        assertEquals("on", u.subTasks[2].entities.settingAction)

        val partition = VoiceTaskExecutor.partitionDeferredUiTasks(u.subTasks.drop(1))
        assertEquals(listOf(ZaraIntent.FLASHLIGHT_CONTROL), partition.immediateSafeTasks.map { it.intent })
        assertEquals(listOf(ZaraIntent.BLUETOOTH_CONTROL), partition.deferredUiTasks.map { it.intent })

        val aggregate = ZaraExecutionContract.aggregateStatus(
            listOf(
                VerifiedStepResult(
                    actionId = "WIFI_CONTROL_0",
                    requestedOperation = u.subTasks[0].rawClause,
                    selectedTool = "zara_wifi",
                    status = ExecutionStatus.WAITING_FOR_USER,
                    actualResult = "Opened Wi-Fi panel",
                    verificationStatus = "wifi_panel_waiting_for_user",
                    userInteractionRequired = true,
                ),
                VerifiedStepResult(
                    actionId = "FLASHLIGHT_CONTROL_2",
                    requestedOperation = u.subTasks[2].rawClause,
                    selectedTool = "zara_flashlight",
                    status = ExecutionStatus.VERIFIED,
                    actualResult = "Flashlight turned on.",
                    verificationStatus = "torch_callback_verified:true",
                    userInteractionRequired = false,
                ),
                VerifiedStepResult(
                    actionId = "BLUETOOTH_CONTROL_1",
                    requestedOperation = u.subTasks[1].rawClause,
                    selectedTool = "bluetooth_control",
                    status = ExecutionStatus.PLANNED,
                    actualResult = "Deferred",
                    verificationStatus = "deferred_until_current_ui_done",
                    userInteractionRequired = true,
                ),
            ),
        )
        assertEquals(ExecutionStatus.PARTIALLY_COMPLETED, aggregate)
    }

    @Test
    fun scenarioE_selectSettingsToggleNode_handlesLabeledAndTwoTargetPreferenceRows() {
        val label = UIElementData(
            text = "Wi-Fi",
            contentDescription = null,
            bounds = BoundsData(40, 200, 400, 280, 220, 240, 360, 80),
            className = "android.widget.TextView",
            isClickable = false,
            isScrollable = false,
            isEditable = false,
            isEnabled = true,
            isFocused = false,
            actions = emptyList(),
            packageName = "com.android.settings",
            viewId = null,
            isCheckable = false,
            isChecked = false,
        )
        val switchWidget = UIElementData(
            text = null,
            contentDescription = null,
            bounds = BoundsData(900, 210, 1020, 270, 960, 240, 120, 60),
            className = "android.widget.Switch",
            isClickable = true,
            isScrollable = false,
            isEditable = false,
            isEnabled = true,
            isFocused = false,
            actions = listOf("click"),
            packageName = "com.android.settings",
            viewId = "android:id/switch_widget",
            isCheckable = true,
            isChecked = true,
        )
        val unrelatedSwitch = switchWidget.copy(
            bounds = BoundsData(900, 610, 1020, 670, 960, 640, 120, 60),
            isChecked = false,
        )

        val picked = ZaraTamilCommandEngine.selectSettingsToggleNode(
            elements = listOf(label, unrelatedSwitch, switchWidget),
            keywords = listOf("wi-fi", "wifi"),
            targetEnabled = false,
        )
        assertNotNull(picked)
        assertEquals(240, picked!!.bounds.centerY)
    }

    // ─── Scenario F: Pure Tamil replay pronoun resolution ────────────────────

    @Test
    fun scenarioF_tamilRepeatPronoun_usesSessionSongAndNeverSearchesAdverb() {
        VoiceSessionContext.shared.recordUserTurn("ஒரு தமிழ் பாடல் சொல்லு", "RECOMMEND_MUSIC")
        VoiceSessionContext.shared.recordAssistantTurn(
            text = "'Vaseegara' (Harris Jayaraj) கேட்கலாம்.",
            recommendedSong = "Vaseegara",
        )
        val u = VoiceIntelligenceEngine.analyze(
            originalTranscript = "அதை மீண்டும் play பண்ணு.",
            finalTranscript = "அதை மீண்டும் play பண்ணு.",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        assertEquals(ZaraIntent.YOUTUBE_PLAY, u.intent)
        assertEquals("Vaseegara", u.subTasks.first().entities.searchQuery)
        assertFalse(u.subTasks.first().clarificationRequired)

        // Without context, must clarify rather than search the adverb "மீண்டும்"
        VoiceSessionContext.shared.clear()
        val cold = VoiceIntelligenceEngine.analyze(
            originalTranscript = "அதை மீண்டும் play பண்ணு.",
            finalTranscript = "அதை மீண்டும் play பண்ணு.",
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
        )
        assertTrue(cold.subTasks.first().clarificationRequired)
        assertNull(cold.subTasks.first().entities.searchQuery)
    }

    // ─── Scenario G: BYOK Gemini resolution + Unified Router lanes ───────────

    @Test
    fun scenarioG_brainChatResolvesGeminiByokEvenWhenDefaultSelectedIsGroq() {
        val brain = BrainChat.resolveEndpointSpec(
            selectedId = "groq",
            endpoints = LlmEndpointCatalog.BUILTINS,
            keyFor = { id -> if (id == LlmEndpointCatalog.GEMINI_ID) "AIzaTestGeminiKey1234567890" else null },
            modelFor = { null },
        )
        assertNotNull(brain)
        assertEquals(LlmEndpointCatalog.GEMINI_ID, brain!!.endpoint.id)
        assertFalse(brain.modelId.isBlank())
    }

    @Test
    fun scenarioG_unifiedRouterSelectsGeminiLanesAndRefusesWithoutGemini() {
        val snapshot = VoiceSessionContext.shared.snapshot()

        val webDecision = ZaraUnifiedRouter.planTurn(
            rawInput = "Hey Zara, check today's weather in Chennai and search news",
            contextSnapshot = snapshot,
            tamilConfigured = false,
            directCommandsEnabled = true,
            hasBrainConfigured = true,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_AGENT_GATEWAY, webDecision.lane)

        val offlineWebDecision = ZaraUnifiedRouter.planTurn(
            rawInput = "Search latest Android 16 news",
            contextSnapshot = snapshot,
            tamilConfigured = false,
            directCommandsEnabled = true,
            hasBrainConfigured = false,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_UNAVAILABLE, offlineWebDecision.lane)

        // Phase 1.4 Gemini-First: even alarms must NOT bypass Gemini when Gemini is unconfigured
        val unconfiguredAlarm = ZaraUnifiedRouter.planTurn(
            rawInput = "நாளைக்கு 7 மணிக்கு அலாரம் வை.",
            contextSnapshot = snapshot,
            tamilConfigured = true,
            directCommandsEnabled = true,
            hasBrainConfigured = false,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_UNAVAILABLE, unconfiguredAlarm.lane)

        val geminiAlarm = ZaraUnifiedRouter.planTurn(
            rawInput = "நாளைக்கு 7 மணிக்கு அலாரம் வை.",
            contextSnapshot = snapshot,
            tamilConfigured = true,
            directCommandsEnabled = true,
            hasBrainConfigured = true,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_AGENT_GATEWAY, geminiAlarm.lane)
        assertEquals(ZaraIntent.SET_ALARM, geminiAlarm.understanding.intent)
        assertEquals(7, geminiAlarm.understanding.subTasks.first().entities.alarmHour)

        // Feature 07 Offline: disconnected internet allows predefined deterministic local commands while refusing online news cleanly
        val offlineTorch = ZaraUnifiedRouter.planTurn(
            rawInput = "Hey Zara, torch on pannu",
            contextSnapshot = snapshot,
            tamilConfigured = true,
            directCommandsEnabled = true,
            hasBrainConfigured = true,
            isDeviceOnline = false,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.OFFLINE_DETERMINISTIC_LOCAL, offlineTorch.lane)

        val offlineNews = ZaraUnifiedRouter.planTurn(
            rawInput = "Latest news sollu",
            contextSnapshot = snapshot,
            tamilConfigured = true,
            directCommandsEnabled = true,
            hasBrainConfigured = true,
            isDeviceOnline = false,
        )
        assertEquals(ZaraUnifiedRouter.RouteLane.OFFLINE_REQUIRES_INTERNET, offlineNews.lane)
    }

    // ─── Scenario H: Wake-word consistency (standby strict vs active strip) ─

    @Test
    fun scenarioH_wakeWordNormalization_consistentAcrossStandbyAndActiveSpeech() {
        val standbyWithHey = StandbyWakeListener.extractWakeCommand("Hey Zara WiFi off pannu")
        assertNotNull(standbyWithHey)
        assertEquals("WiFi off pannu", standbyWithHey!!.trailingCommand)

        val standbyTamil = StandbyWakeListener.extractWakeCommand("ஹே ஜாரா நேரம் என்ன")
        assertNotNull(standbyTamil)

        // Standby stays conservative against accidental mid-conversation "Zara" false wakes
        assertNull(StandbyWakeListener.extractWakeCommand("Zara WiFi off pannu"))

        // Active conversation strips both "Hey Zara ..." and direct "Zara ..." cleanly
        assertEquals(
            "WhatsApp open panni Amma-ku message anuppu",
            ZaraTamilCommandEngine.stripLeadingWakePhrase("ZARA WhatsApp open panni Amma-ku message anuppu"),
        )
        assertEquals(
            "WhatsApp open panni Amma-ku message anuppu",
            ZaraTamilCommandEngine.stripLeadingWakePhrase("Hey Zara WhatsApp open panni Amma-ku message anuppu"),
        )
        assertEquals("Play Zara Zara", ZaraTamilCommandEngine.stripLeadingWakePhrase("Play Zara Zara"))
        assertEquals("Sara-ku call pannu", ZaraTamilCommandEngine.stripLeadingWakePhrase("Sara-ku call pannu"))
    }
}
