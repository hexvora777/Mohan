package com.aura.aura_ui.zara

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.memory.PiiFirewall
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.mcp.bridge.AppMediaBridge
import com.aura.aura_ui.mcp.bridge.AppNotificationBridge
import com.aura.aura_ui.mcp.bridge.AppSystemIntentBridge
import com.aura.mcp.bridge.MediaCommand
import com.aura.mcp.bridge.SpecialAccessState
import com.aura.mcp.bridge.SystemIntentSpec
import java.util.Locale

/**
 * Unified Multi-Task & Conversational Voice Execution Coordinator for ZARA AI.
 *
 * Replaces scattered siloed handlers (`ZaraTamilCommandEngine` early returns vs `VoiceFastBrain`
 * vs `AgentCore`) with one cohesive execution pipeline driven by [VoiceUnderstanding] and backed
 * by [VoiceSessionContext] and [ZaraDiagnosticTracer].
 */
object VoiceTaskExecutor {

    private const val TAG = "VoiceTaskExecutor"

    data class ExecutionOutcome(
        val handled: Boolean,
        val replyText: String = "",
        val summaryTitle: String = "Zara",
        val didPlaceCall: Boolean = false,
        val didEnterStandby: Boolean = false,
        val streamedViaTts: Boolean = false,
        val shouldDelegateToAgentCore: Boolean = false,
        val agentPromptOverride: String? = null,
        val providerModel: String = "native_zara",
        val toolArguments: List<String> = emptyList(),
        val toolResultSummary: String = "",
        val responseStatus: String = "ok",
        val errors: List<String> = emptyList(),
        val aiInputSummary: String = "",
    )

    suspend fun execute(
        context: Context,
        understanding: VoiceUnderstanding,
        isActiveConversation: Boolean,
        source: String,
        onBeforeCall: (() -> Unit)? = null,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)? = null,
    ): ExecutionOutcome {
        val replyMode = ZaraLanguagePolicy.resolveReplyMode(context, understanding.normalizedText)
        val tamil = replyMode == ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
        val rawText = understanding.finalTranscript.trim()
        val lower = rawText.lowercase(Locale.ROOT)
        val snapshot = VoiceSessionContext.shared.snapshot()

        // 0. Pending multi-contact call disambiguation ("2", "Hari Amma", "cancel")
        if (ZaraConfigStore.isDirectCommandsEnabled(context)) {
            ZaraTamilCommandEngine.tryResolvePendingCall(
                context = context,
                clean = rawText,
                lower = lower,
                tamil = tamil,
                onBeforeCall = onBeforeCall,
            )?.let { pendingCall ->
                VoiceSessionContext.shared.recordUserTurn(rawText, ZaraIntent.PHONE_CALL.name)
                VoiceSessionContext.shared.recordAssistantTurn(
                    text = pendingCall.replyText,
                    actionSummary = "Pending call resolved",
                )
                return ExecutionOutcome(
                    handled = true,
                    replyText = pendingCall.replyText,
                    summaryTitle = "Call",
                    didPlaceCall = pendingCall.didPlaceCall,
                    providerModel = "native_call_resolver",
                    toolArguments = listOf("resolve_pending_call"),
                    toolResultSummary = pendingCall.replyText,
                )
            }
        }

        // 1. Pending clarification slot resolution (e.g., WhatsApp/SMS body or alarm time)
        VoiceSessionContext.shared.consumePendingClarification()?.let { (pending, remaining) ->
            val cancelWords = setOf("cancel", "stop", "vendam", "venda", "leave it", "nevermind", "வேண்டாம்", "நிறுத்து")
            if (lower in cancelWords || lower == "no") {
                val cancelReply = if (tamil) "சரி, cancel பண்ணிட்டேன்." else "Okay, cancelled that request."
                VoiceSessionContext.shared.recordUserTurn(rawText, "CANCEL")
                VoiceSessionContext.shared.recordAssistantTurn(cancelReply)
                return ExecutionOutcome(
                    handled = true,
                    replyText = cancelReply,
                    summaryTitle = "Cancelled",
                    providerModel = "native_clarification",
                    toolArguments = listOf("cancel_pending_clarification"),
                    toolResultSummary = cancelReply,
                )
            }

            // If user clearly switched to a completely different explicit command, drop stale clarification
            // and fall through to normal execution of the new command.
            val switchedIntent = understanding.intent !in setOf(
                ZaraIntent.CONVERSATION,
                ZaraIntent.QUESTION_ANSWER,
                ZaraIntent.UNKNOWN,
            ) && understanding.intent != pending.task.intent

            if (!switchedIntent) {
                return resolvePendingClarificationTurn(
                    context = context,
                    pending = pending,
                    remainingTasks = remaining,
                    userReply = rawText,
                    tamil = tamil,
                    onBeforeCall = onBeforeCall,
                )
            }
        }

        // 2. Determine whether to delegate to Koog/MCP AgentCore (screen automation, web search,
        // calendar events, reminders, or disabled direct commands).
        if (!ZaraConfigStore.isDirectCommandsEnabled(context) && requiresDeviceAction(understanding)) {
            return ExecutionOutcome(
                handled = false,
                shouldDelegateToAgentCore = true,
                agentPromptOverride = buildAgentPromptWithContext(understanding, snapshot),
                providerModel = resolveActiveBrainLabel(context),
                aiInputSummary = rawText.take(120),
            )
        }

        if (shouldDelegateWholePlanToAgentCore(understanding)) {
            VoiceSessionContext.shared.recordUserTurn(rawText, understanding.intent.name)
            return ExecutionOutcome(
                handled = false,
                shouldDelegateToAgentCore = true,
                agentPromptOverride = buildAgentPromptWithContext(understanding, snapshot),
                providerModel = resolveActiveBrainLabel(context),
                aiInputSummary = buildAgentPromptWithContext(understanding, snapshot).take(160),
            )
        }

        // 3. Execute all planned subTasks sequentially in `taskOrder`
        VoiceSessionContext.shared.recordUserTurn(rawText, understanding.intent.name)

        val orderedTasks = understanding.taskOrder.mapNotNull { orderId ->
            understanding.subTasks.firstOrNull { it.order == orderId }
        }.ifEmpty { understanding.subTasks }

        val stepReplies = mutableListOf<String>()
        val toolArgs = mutableListOf<String>()
        val toolResults = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var providerModel = "native_zara"
        var didPlaceCall = false
        var didEnterStandby = false
        var streamedViaTts = false
        var aiInputSummary = understanding.normalizedText.take(140)

        var lastProducedSongTitle: String? = null
        var lastProducedArtist: String? = null
        var recordedSearchQuery: String? = null
        var recordedContactName: String? = null
        var recordedOpenedApp: String? = null

        for (index in orderedTasks.indices) {
            val task = orderedTasks[index]
            if (didEnterStandby) break

            val stepOutcome = executeSingleTask(
                context = context,
                task = task,
                understanding = understanding,
                snapshot = snapshot,
                tamil = tamil,
                isActiveConversation = isActiveConversation,
                priorProducedSongTitle = lastProducedSongTitle,
                remainingTasks = orderedTasks.drop(index + 1),
                onBeforeCall = onBeforeCall,
                onStreamSentence = if (orderedTasks.size == 1) onStreamSentence else null,
            )

            if (stepOutcome.shouldDelegateToAgentCore) {
                return ExecutionOutcome(
                    handled = false,
                    shouldDelegateToAgentCore = true,
                    agentPromptOverride = buildAgentPromptWithContext(understanding, snapshot),
                    providerModel = resolveActiveBrainLabel(context),
                    toolArguments = toolArgs,
                    aiInputSummary = buildAgentPromptWithContext(understanding, snapshot).take(160),
                )
            }

            if (stepOutcome.reply.isNotBlank()) stepReplies += stepOutcome.reply
            stepOutcome.toolArg?.let { toolArgs += it }
            stepOutcome.toolResult?.let { toolResults += it }
            stepOutcome.error?.let { errors += it }
            stepOutcome.providerModel?.let { providerModel = it }
            stepOutcome.aiInputSummary?.let { aiInputSummary = it }

            if (stepOutcome.didPlaceCall) didPlaceCall = true
            if (stepOutcome.didEnterStandby) didEnterStandby = true
            if (stepOutcome.streamedViaTts) streamedViaTts = true
            stepOutcome.producedSongTitle?.let { lastProducedSongTitle = it }
            stepOutcome.producedArtist?.let { lastProducedArtist = it }
            stepOutcome.recordedSearchQuery?.let { recordedSearchQuery = it }
            stepOutcome.recordedContactName?.let { recordedContactName = it }
            stepOutcome.recordedOpenedApp?.let { recordedOpenedApp = it }

            if (stepOutcome.pausedForClarification) {
                // Remaining follow-up tasks (if any) are stored with the pending clarification.
                break
            }
        }

        val combinedReply = stepReplies
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank {
                if (tamil) "சொல்லுங்க, உங்களுக்கு என்ன help வேணும்?" else "How can I help you?"
            }

        VoiceSessionContext.shared.recordAssistantTurn(
            text = combinedReply,
            recommendedSong = lastProducedSongTitle,
            recommendedArtist = lastProducedArtist,
            searchQuery = recordedSearchQuery,
            contactName = recordedContactName,
            openedApp = recordedOpenedApp,
            actionSummary = orderedTasks.joinToString(" -> ") { it.action },
        )

        val summaryTitle = when {
            orderedTasks.size > 1 -> "Zara (${orderedTasks.size} steps)"
            else -> orderedTasks.firstOrNull()?.intent?.name
                ?.lowercase(Locale.ROOT)
                ?.replace('_', ' ')
                ?.replaceFirstChar { it.uppercase() }
                ?: "Zara"
        }

        return ExecutionOutcome(
            handled = true,
            replyText = combinedReply,
            summaryTitle = summaryTitle,
            didPlaceCall = didPlaceCall,
            didEnterStandby = didEnterStandby,
            streamedViaTts = streamedViaTts,
            shouldDelegateToAgentCore = false,
            providerModel = providerModel,
            toolArguments = toolArgs,
            toolResultSummary = toolResults.joinToString(" | ").ifBlank { combinedReply },
            responseStatus = if (errors.isEmpty()) "ok" else "partial_or_error",
            errors = errors,
            aiInputSummary = aiInputSummary,
        )
    }

    private data class SingleStepResult(
        val reply: String = "",
        val toolArg: String? = null,
        val toolResult: String? = null,
        val error: String? = null,
        val providerModel: String? = null,
        val aiInputSummary: String? = null,
        val didPlaceCall: Boolean = false,
        val didEnterStandby: Boolean = false,
        val streamedViaTts: Boolean = false,
        val pausedForClarification: Boolean = false,
        val shouldDelegateToAgentCore: Boolean = false,
        val producedSongTitle: String? = null,
        val producedArtist: String? = null,
        val recordedSearchQuery: String? = null,
        val recordedContactName: String? = null,
        val recordedOpenedApp: String? = null,
    )

    private suspend fun executeSingleTask(
        context: Context,
        task: VoiceSubTask,
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamil: Boolean,
        isActiveConversation: Boolean,
        priorProducedSongTitle: String?,
        remainingTasks: List<VoiceSubTask>,
        onBeforeCall: (() -> Unit)?,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)?,
    ): SingleStepResult {
        val clause = task.rawClause
        val lower = clause.lowercase(Locale.ROOT)
        val entities = task.entities

        return when (task.intent) {
            ZaraIntent.STANDBY -> {
                val standby = ZaraTamilCommandEngine.tryStandbyCommand(clause, lower, tamil)
                SingleStepResult(
                    reply = standby?.replyText ?: if (tamil) "சரி, standby mode-க்கு போறேன்." else "Okay, entering standby mode.",
                    toolArg = "standby_mode",
                    toolResult = "standby_enabled",
                    didEnterStandby = true,
                )
            }

            ZaraIntent.CREATOR_IDENTITY -> {
                val reply = ZaraTamilCommandEngine.tryCreatorIdentityQuestion(lower, tamil)
                    ?: "I am ZARA AI, created by MOHANRAJ."
                SingleStepResult(reply = reply, toolArg = "creator_identity", toolResult = "identity_replied")
            }

            ZaraIntent.TIME_DATE -> {
                val reply = ZaraTamilCommandEngine.tryTimeDateReply(lower, tamil)
                    ?: ""
                SingleStepResult(reply = reply, toolArg = "time_date", toolResult = reply)
            }

            ZaraIntent.GREETING_THANKS -> {
                val reply = ZaraTamilCommandEngine.tryGreetingOrThanks(clause, lower, tamil, isActiveConversation)
                    ?: if (tamil) "சொல்லுங்க, என்ன பண்ணணும்?" else "Yes, how can I help?"
                SingleStepResult(reply = reply, toolArg = "greeting_thanks", toolResult = reply)
            }

            ZaraIntent.RECOMMEND_MUSIC -> {
                val historyPairs = snapshot.recentTurns.map { it.role to it.text }
                val suggestion = VoiceFastBrain.recommendSong(context, clause, historyPairs)
                SingleStepResult(
                    reply = suggestion.spokenReply,
                    toolArg = "recommend_music(query=${clause.take(60)})",
                    toolResult = "recommended=${suggestion.songTitle}",
                    providerModel = suggestion.providerModel,
                    producedSongTitle = suggestion.songTitle,
                    producedArtist = suggestion.artist,
                )
            }

            ZaraIntent.CONVERSATION, ZaraIntent.QUESTION_ANSWER -> {
                handleConversationalOrQa(
                    context = context,
                    task = task,
                    understanding = understanding,
                    snapshot = snapshot,
                    tamil = tamil,
                    onStreamSentence = onStreamSentence,
                )
            }

            ZaraIntent.YOUTUBE_SEARCH, ZaraIntent.YOUTUBE_PLAY, ZaraIntent.MUSIC_PLAYBACK -> {
                val rawSongOrQuery = entities.songTitle ?: entities.searchQuery
                val resolvedQuery = priorProducedSongTitle
                    ?: rawSongOrQuery
                    ?: if (task.dependsOnOrder != null || VoiceIntelligenceEngine.containsMediaPronoun(clause)) {
                        snapshot.lastRecommendedSong ?: snapshot.lastSearchQuery
                    } else {
                        null
                    }

                if (resolvedQuery.isNullOrBlank()) {
                    val q = if (task.intent == ZaraIntent.YOUTUBE_SEARCH) {
                        if (tamil) "YouTube-ல என்ன search பண்ணணும்னு சொல்லுங்க." else "What would you like me to search on YouTube?"
                    } else {
                        if (tamil) "எந்த song play பண்ணணும்னு சொல்லுங்க." else "Which song would you like me to play?"
                    }
                    VoiceSessionContext.shared.setPendingClarification(
                        task = task,
                        originalUtterance = understanding.originalTranscript,
                        question = q,
                        remainingTasks = remainingTasks,
                    )
                    SingleStepResult(
                        reply = q,
                        toolArg = "${task.action}(clarification)",
                        toolResult = "clarification_requested",
                        pausedForClarification = true,
                    )
                } else {
                    val launchReply = ZaraTamilCommandEngine.launchYouTubeQuery(context, resolvedQuery, tamil)
                    SingleStepResult(
                        reply = launchReply,
                        toolArg = "${task.action}(query=$resolvedQuery)",
                        toolResult = launchReply,
                        recordedSearchQuery = resolvedQuery,
                        producedSongTitle = resolvedQuery,
                        recordedOpenedApp = "YouTube",
                    )
                }
            }

            ZaraIntent.OPEN_APPLICATION, ZaraIntent.DEVICE_SETTINGS -> {
                val targetApp = entities.targetApplication
                    ?: if (task.intent == ZaraIntent.DEVICE_SETTINGS) "Settings" else null
                if (targetApp.isNullOrBlank()) {
                    val q = if (tamil) "எந்த app open பண்ணணும்னு சொல்லுங்க." else "Which app would you like me to open?"
                    SingleStepResult(reply = q, toolArg = "open_app(missing_name)", toolResult = "clarification_requested", pausedForClarification = true)
                } else if (targetApp.equals("YouTube", ignoreCase = true) && task.intent == ZaraIntent.OPEN_APPLICATION) {
                    val res = ZaraTamilCommandEngine.launchYouTubeHome(context, tamil)
                    SingleStepResult(
                        reply = res,
                        toolArg = "open_app(YouTube)",
                        toolResult = res,
                        recordedOpenedApp = "YouTube",
                    )
                } else {
                    val launched = ZaraTamilCommandEngine.launchInstalledAppByName(context, targetApp, tamil)
                    if (launched != null) {
                        SingleStepResult(
                            reply = launched,
                            toolArg = "open_app($targetApp)",
                            toolResult = launched,
                            recordedOpenedApp = targetApp,
                        )
                    } else {
                        val missing = if (tamil) "$targetApp app இந்த device-ல கிடைக்கல." else "I couldn't find $targetApp installed on this device."
                        SingleStepResult(
                            reply = missing,
                            toolArg = "open_app($targetApp)",
                            toolResult = "not_installed",
                            error = "app_not_found:$targetApp",
                        )
                    }
                }
            }

            ZaraIntent.PHONE_CALL -> {
                val resolvedContact = entities.contactName ?: if (VoiceIntelligenceEngine.containsMediaPronoun(clause)) snapshot.lastContactName else null
                val res = ZaraTamilCommandEngine.executeCallByEntities(
                    context = context,
                    contactName = resolvedContact,
                    phoneNumber = entities.phoneNumber,
                    rawClause = clause,
                    tamil = tamil,
                    onBeforeCall = if (remainingTasks.isEmpty()) onBeforeCall else null,
                )
                SingleStepResult(
                    reply = res.replyText,
                    toolArg = "phone_call(contact=${resolvedContact.orEmpty()},number=${if (entities.phoneNumber != null) "<number>" else ""})",
                    toolResult = res.replyText,
                    didPlaceCall = res.didPlaceCall && remainingTasks.isEmpty(),
                    recordedContactName = resolvedContact,
                )
            }

            ZaraIntent.CONTACT_LOOKUP -> {
                val name = entities.contactName
                if (name.isNullOrBlank()) {
                    SingleStepResult(
                        reply = if (tamil) "யாரோட contact number பார்க்கணும்?" else "Which contact would you like me to look up?",
                        toolArg = "contact_lookup(missing_name)",
                        toolResult = "clarification_requested",
                    )
                } else {
                    val res = ZaraTamilCommandEngine.resolveContactLookup(context, name)
                    val reply = when (res) {
                        is ZaraTamilCommandEngine.ContactLookupResult.ExactUnique ->
                            if (tamil) "${res.displayName} contact கிடைச்சது: ${res.number}." else "Found ${res.displayName}: ${res.number}."
                        is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous -> {
                            val names = res.candidates.take(4).joinToString(", ") { it.first }
                            if (tamil) "பல contacts கிடைச்சிருக்கு: $names." else "Multiple matching contacts found: $names."
                        }
                        ZaraTamilCommandEngine.ContactLookupResult.MissingPermission ->
                            if (tamil) "Contacts access permission இல்ல. Contacts permission allow பண்ணுங்க." else "Contacts permission is needed to look up saved contacts."
                        ZaraTamilCommandEngine.ContactLookupResult.NotFound ->
                            if (tamil) "'$name' பெயர்ல saved contact எதுவும் கிடைக்கல." else "No saved contact matched '$name'."
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "contact_lookup(name=$name)",
                        toolResult = reply,
                        recordedContactName = name,
                    )
                }
            }

            ZaraIntent.WHATSAPP_MESSAGE -> {
                val recipient = entities.contactName ?: entities.phoneNumber
                val body = entities.messageContent
                when {
                    recipient.isNullOrBlank() -> {
                        val q = if (tamil) "WhatsApp-ல யாருக்கு message அனுப்பணும்?" else "Who should I message on WhatsApp?"
                        VoiceSessionContext.shared.setPendingClarification(task, understanding.originalTranscript, q, remainingTasks)
                        SingleStepResult(reply = q, toolArg = "whatsapp(clarify_recipient)", toolResult = "clarification_requested", pausedForClarification = true)
                    }
                    task.clarificationRequired || body.isNullOrBlank() -> {
                        val q = understanding.clarificationQuestion?.takeIf { understanding.subTasks.size == 1 }
                            ?: if (tamil) "WhatsApp-ல $recipient-க்கு என்ன message அனுப்பணும்?" else "What message should I send to $recipient on WhatsApp?"
                        VoiceSessionContext.shared.setPendingClarification(
                            task = task.copy(entities = entities.copy(contactName = recipient)),
                            originalUtterance = understanding.originalTranscript,
                            question = q,
                            remainingTasks = remainingTasks,
                        )
                        SingleStepResult(
                            reply = q,
                            toolArg = "whatsapp(clarify_message,recipient=$recipient)",
                            toolResult = "clarification_requested",
                            pausedForClarification = true,
                            recordedContactName = recipient,
                        )
                    }
                    else -> {
                        val res = ZaraTamilCommandEngine.openWhatsAppChat(context, recipient, body, tamil)
                        SingleStepResult(
                            reply = res,
                            toolArg = "whatsapp(recipient=$recipient,message=<${body.length}c>)",
                            toolResult = res,
                            recordedContactName = recipient,
                            recordedOpenedApp = "WhatsApp",
                        )
                    }
                }
            }

            ZaraIntent.SMS_MESSAGE -> {
                val recipient = entities.contactName ?: entities.phoneNumber
                val body = entities.messageContent
                when {
                    recipient.isNullOrBlank() -> {
                        val q = if (tamil) "யாருக்கு SMS அனுப்பணும்?" else "Who should I send the SMS to?"
                        VoiceSessionContext.shared.setPendingClarification(task, understanding.originalTranscript, q, remainingTasks)
                        SingleStepResult(reply = q, toolArg = "sms(clarify_recipient)", toolResult = "clarification_requested", pausedForClarification = true)
                    }
                    task.clarificationRequired || body.isNullOrBlank() -> {
                        val q = understanding.clarificationQuestion?.takeIf { understanding.subTasks.size == 1 }
                            ?: if (tamil) "$recipient-க்கு என்ன SMS message அனுப்பணும்?" else "What SMS message should I send to $recipient?"
                        VoiceSessionContext.shared.setPendingClarification(
                            task = task.copy(entities = entities.copy(contactName = recipient)),
                            originalUtterance = understanding.originalTranscript,
                            question = q,
                            remainingTasks = remainingTasks,
                        )
                        SingleStepResult(
                            reply = q,
                            toolArg = "sms(clarify_message,recipient=$recipient)",
                            toolResult = "clarification_requested",
                            pausedForClarification = true,
                            recordedContactName = recipient,
                        )
                    }
                    else -> dispatchSmsPreFill(context, recipient, body, tamil)
                }
            }

            ZaraIntent.BLUETOOTH_CONTROL -> {
                val res = ZaraTamilCommandEngine.openBluetoothSettings(context, tamil, entities.settingAction)
                SingleStepResult(reply = res, toolArg = "bluetooth_settings(action=${entities.settingAction ?: "open"})", toolResult = res)
            }

            ZaraIntent.WIFI_CONTROL -> {
                val res = ZaraTamilCommandEngine.openWifiPanel(context, tamil)
                SingleStepResult(reply = res, toolArg = "wifi_panel", toolResult = res)
            }

            ZaraIntent.FLASHLIGHT_CONTROL -> {
                val on = entities.settingAction != "off"
                val res = ZaraTamilCommandEngine.toggleFlashlight(context, on, tamil)
                SingleStepResult(reply = res, toolArg = "flashlight(on=$on)", toolResult = res)
            }

            ZaraIntent.VOLUME_CONTROL -> {
                val res = ZaraTamilCommandEngine.adjustVolumeFromUtterance(context, lower, tamil)
                    ?: if (tamil) "Volume எவ்வளவு adjust பண்ணணும்னு சொல்லுங்க." else "Please tell me how to adjust the volume."
                SingleStepResult(reply = res, toolArg = "volume_control", toolResult = res)
            }

            ZaraIntent.DEVICE_STATUS -> {
                val reply = if (lower.contains("storage") || lower.contains("space") || lower.contains("memory") || lower.contains("ஸ்டோரேஜ்")) {
                    ZaraTamilCommandEngine.readStorageStatus(context, tamil)
                } else {
                    ZaraTamilCommandEngine.readBatteryStatus(context, tamil)
                }
                SingleStepResult(reply = reply, toolArg = "device_status", toolResult = reply)
            }

            ZaraIntent.SET_ALARM -> {
                val hour = entities.alarmHour
                val minute = entities.alarmMinute ?: 0
                if (hour == null) {
                    val q = understanding.clarificationQuestion?.takeIf { understanding.subTasks.size == 1 }
                        ?: if (tamil) "எந்த நேரத்துக்கு alarm set பண்ணணும்?" else "What time should I set the alarm for?"
                    VoiceSessionContext.shared.setPendingClarification(task, understanding.originalTranscript, q, remainingTasks)
                    SingleStepResult(reply = q, toolArg = "set_alarm(clarify_time)", toolResult = "clarification_requested", pausedForClarification = true)
                } else {
                    val direct = ZaraTamilCommandEngine.setAlarmFromParsed(context, hour, minute, tamil, entities.date)
                    val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
                    val reply = if (direct != null) {
                        if (!entities.date.isNullOrBlank() && tamil) {
                            "${entities.date} $hhmm-க்கு alarm set பண்ணிட்டேன்."
                        } else if (!entities.date.isNullOrBlank()) {
                            "Alarm set for ${entities.date} at $hhmm."
                        } else {
                            direct
                        }
                    } else {
                        if (tamil) "Alarm app open பண்ண முடியல." else "Could not open the Clock app to set the alarm."
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "set_alarm(hour=$hour,minute=$minute,date=${entities.date.orEmpty()})",
                        toolResult = reply,
                        error = if (direct == null) "alarm_intent_failed" else null,
                    )
                }
            }

            ZaraIntent.SET_TIMER -> {
                val secs = entities.durationSeconds
                if (secs == null || secs <= 0) {
                    val q = if (tamil) "எவ்வளவு நேரத்துக்கு timer set பண்ணணும்?" else "How long should I set the timer for?"
                    SingleStepResult(reply = q, toolArg = "set_timer(clarify_duration)", toolResult = "clarification_requested", pausedForClarification = true)
                } else {
                    val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.SetTimer(secs, null))
                    val reply = if (res.success) {
                        if (tamil) "$secs விநாடி timer set பண்ணிட்டேன்." else "Timer set for $secs seconds."
                    } else {
                        res.error ?: if (tamil) "Timer set பண்ண முடியல." else "Could not set timer."
                    }
                    SingleStepResult(reply = reply, toolArg = "set_timer(seconds=$secs)", toolResult = reply)
                }
            }

            ZaraIntent.SHOW_ALARMS -> {
                val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.ShowAlarms)
                val reply = if (res.success) {
                    if (tamil) "Alarms open பண்ணிட்டேன்." else "Opened your alarms."
                } else {
                    res.error ?: if (tamil) "Alarms open பண்ண முடியல." else "Could not open alarms."
                }
                SingleStepResult(reply = reply, toolArg = "show_alarms", toolResult = reply)
            }

            ZaraIntent.NAVIGATION -> {
                val dest = entities.location
                if (dest.isNullOrBlank()) {
                    val q = if (tamil) "எந்த இடத்துக்கு route போடணும்?" else "Where would you like to navigate?"
                    SingleStepResult(reply = q, toolArg = "navigate(missing_destination)", toolResult = "clarification_requested", pausedForClarification = true)
                } else {
                    val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.Navigate(dest, null))
                    val reply = if (res.success) {
                        if (tamil) "$dest-க்கு navigation start பண்றேன்." else "Starting navigation to $dest."
                    } else {
                        res.error ?: if (tamil) "Maps open பண்ண முடியல." else "Could not open Maps for navigation."
                    }
                    SingleStepResult(reply = reply, toolArg = "navigate(dest=$dest)", toolResult = reply, recordedOpenedApp = "Maps")
                }
            }

            ZaraIntent.MEDIA_CONTROL -> {
                val bridge = AppMediaBridge(context)
                if (bridge.accessState() != SpecialAccessState.ENABLED) {
                    val msg = if (tamil) {
                        "Media control பண்ண Notification access permission தேவை. Settings-ல allow பண்ணுங்க."
                    } else {
                        "Media controls require Notification Access permission to control active players."
                    }
                    SingleStepResult(reply = msg, toolArg = "media_control(no_permission)", toolResult = "permission_required", error = "notification_access_disabled")
                } else {
                    val cmd = when (entities.mediaAction) {
                        "next" -> MediaCommand.NEXT
                        "previous" -> MediaCommand.PREVIOUS
                        "pause" -> MediaCommand.PAUSE
                        "stop" -> MediaCommand.STOP
                        else -> MediaCommand.PLAY
                    }
                    val res = bridge.sendCommand(null, cmd)
                    val reply = if (res.success) {
                        if (tamil) "Media $cmd apply பண்ணிட்டேன்." else "Done: $cmd."
                    } else {
                        res.error ?: if (tamil) "இப்போ active media player எதுவும் இல்ல." else "No active media session found."
                    }
                    SingleStepResult(reply = reply, toolArg = "media_control(${cmd.name})", toolResult = reply)
                }
            }

            ZaraIntent.NOTIFICATION_READ -> {
                val bridge = AppNotificationBridge(context)
                if (bridge.accessState() != SpecialAccessState.ENABLED) {
                    val msg = if (tamil) {
                        "Notifications படிக்க Notification access permission இல்ல. Settings-ல ZARA-க்கு allow பண்ணுங்க."
                    } else {
                        "Notification access isn't enabled yet, so I can't read your notifications."
                    }
                    SingleStepResult(reply = msg, toolArg = "notifications_read(disabled)", toolResult = "permission_required")
                } else {
                    val items = bridge.activeNotifications()
                    val safeItems = items.filter { n ->
                        val body = "${n.title.orEmpty()} ${n.text.orEmpty()}"
                        !PiiFirewall.isLikelySensitive(body) &&
                            !body.contains("otp", ignoreCase = true) &&
                            !body.contains("verification code", ignoreCase = true) &&
                            !body.contains("password", ignoreCase = true)
                    }.take(4)
                    val reply = if (items.isEmpty()) {
                        if (tamil) "இப்போ notifications எதுவும் இல்ல." else "You have no active notifications right now."
                    } else if (safeItems.isEmpty()) {
                        if (tamil) "${items.size} sensitive / OTP notifications இருக்கு — privacy-க்காக அதை நான் சத்தமா படிக்கல." else "You have ${items.size} sensitive notifications (such as OTP or private alerts) that I'm keeping private."
                    } else {
                        val summary = safeItems.joinToString("; ") {
                            val t = SecretPatterns.redact(it.title.orEmpty())
                            val msg = SecretPatterns.redact(it.text.orEmpty()).take(60)
                            "${it.appName}: $t $msg".trim()
                        }
                        if (tamil) "Recent notifications: $summary." else "Recent notifications: $summary."
                    }
                    SingleStepResult(reply = reply, toolArg = "notifications_read(count=${items.size})", toolResult = "read=${safeItems.size},total=${items.size}")
                }
            }

            ZaraIntent.WEB_SEARCH, ZaraIntent.CALENDAR_EVENT, ZaraIntent.REMINDER,
            ZaraIntent.SCREEN_AUTOMATION, ZaraIntent.UNKNOWN, -> {
                SingleStepResult(shouldDelegateToAgentCore = true)
            }
        }
    }

    private suspend fun handleConversationalOrQa(
        context: Context,
        task: VoiceSubTask,
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamil: Boolean,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)?,
    ): SingleStepResult {
        val raw = task.rawClause
        val lower = raw.lowercase(Locale.ROOT)
        val brainLabel = resolveActiveBrainLabel(context)
        val contextSummary = buildContextSummaryForPrompt(snapshot)
        val history = snapshot.recentTurns.map { it.role to it.text }
        val inputToModel = buildContextAugmentedUserInput(raw, understanding, snapshot)

        // Direct accurate context recall check (e.g. "Hey Zara, naan sonnadhu purinjucha?")
        val asksUnderstanding = lower.contains("purinjucha") ||
            lower.contains("purinjidha") ||
            lower.contains("did you understand") ||
            lower.contains("what did i say") ||
            lower.contains("புரிஞ்சுச்சா") ||
            lower.contains("புரிஞ்சதா")

        if (asksUnderstanding && BrainChat.resolve(context) == null && snapshot.lastUserUtterance != null) {
            val prev = snapshot.lastUserUtterance
            val reply = if (tamil) {
                "ஆமா, நல்லா புரிஞ்சது! நீங்க முன்னாடி \"$prev\"-னு சொன்னீங்க."
            } else {
                "Yes, I understood clearly — earlier you asked about \"$prev\"."
            }
            return SingleStepResult(
                reply = reply,
                toolArg = "context_recall",
                toolResult = "recalled_last_turn",
                providerModel = "session_context",
                aiInputSummary = inputToModel.take(140),
            )
        }

        // Fast streaming Brain route when configured
        if (onStreamSentence != null && BrainChat.resolve(context) != null) {
            val streamed = VoiceFastBrain.streamReply(
                context = context,
                userText = inputToModel,
                recentTurns = history,
                contextSummary = contextSummary,
                onChunk = onStreamSentence,
            )
            if (!streamed.isNullOrBlank()) {
                return SingleStepResult(
                    reply = streamed,
                    toolArg = "fast_brain_stream",
                    toolResult = "streamed_ok",
                    providerModel = brainLabel,
                    streamedViaTts = true,
                    aiInputSummary = inputToModel.take(140),
                )
            }
        }

        // Single-sentence completion if invoked inside multi-step plan (or if stream wasn't passed)
        val brain = BrainChat.resolve(context)
        if (brain != null) {
            val replyMode = ZaraLanguagePolicy.resolveReplyMode(context, raw)
            val tamilMix = replyMode == ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
            val prompt = buildString {
                appendLine(
                    ZaraLanguagePolicy.buildConversationalSystemPrompt(
                        mode = replyMode,
                        contextSummary = contextSummary,
                        detailedRequested = ZaraLanguagePolicy.isExplanationRequest(raw),
                    ),
                )
                append("User: ").append(inputToModel)
            }
            val reply = BrainChat.complete(
                brain = brain,
                prompt = prompt,
                temperature = 0.5,
                httpClient = VoiceFastBrain.streamClient,
            )
                ?.let { VoiceFastBrain.cleanForSpeech(it, tamilMix) }
                ?.takeIf { it.isNotBlank() }
            if (reply != null) {
                return SingleStepResult(
                    reply = reply,
                    toolArg = "fast_brain_complete",
                    toolResult = "ok",
                    providerModel = brainLabel,
                    aiInputSummary = inputToModel.take(140),
                )
            }
        }

        // Delegate to AgentCore only if single-turn QA fails/unconfigured so web tools/memory can still respond,
        // unless it's a bare wake/noise phrase without an AI backend.
        val unrequestedApp = ZaraTamilCommandEngine.findUnrequestedBareAppMatch(context, raw)
        if (unrequestedApp != null && !ZaraTamilCommandEngine.hasExplicitOpenVerb(lower)) {
            val promptReply = if (tamil) {
                "$unrequestedApp பத்தி என்ன பண்ணணும்? Open பண்ணணுமா இல்ல தகவல் வேணுமா?"
            } else {
                "What would you like to do with $unrequestedApp?"
            }
            return SingleStepResult(reply = promptReply, toolArg = "clarify_bare_app($unrequestedApp)", toolResult = "clarification_requested")
        }

        return SingleStepResult(shouldDelegateToAgentCore = true)
    }

    private suspend fun resolvePendingClarificationTurn(
        context: Context,
        pending: VoiceSessionContext.PendingClarification,
        remainingTasks: List<VoiceSubTask>,
        userReply: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): ExecutionOutcome {
        val cleanReply = userReply.trim()
        VoiceSessionContext.shared.recordUserTurn(cleanReply, pending.task.intent.name)
        val replySteps = mutableListOf<String>()
        val toolArgs = mutableListOf<String>()
        var recordedContact: String? = pending.task.entities.contactName
        var recordedApp: String? = null

        val pTask = pending.task
        when (pTask.intent) {
            ZaraIntent.WHATSAPP_MESSAGE -> {
                val recipient = pTask.entities.contactName ?: pTask.entities.phoneNumber
                if (recipient.isNullOrBlank()) {
                    val cleanRec = VoiceIntelligenceEngine.extractCleanContactEntity(cleanReply) ?: cleanReply
                    val q = if (tamil) "WhatsApp-ல $cleanRec-க்கு என்ன message அனுப்பணும்?" else "What message should I send to $cleanRec on WhatsApp?"
                    VoiceSessionContext.shared.setPendingClarification(
                        pTask.copy(entities = pTask.entities.copy(contactName = cleanRec)),
                        pending.originalUtterance,
                        q,
                        remainingTasks,
                    )
                    replySteps += q
                } else {
                    val res = ZaraTamilCommandEngine.openWhatsAppChat(context, recipient, cleanReply, tamil)
                    replySteps += res
                    toolArgs += "whatsapp(recipient=$recipient,message=<${cleanReply.length}c>)"
                    recordedContact = recipient
                    recordedApp = "WhatsApp"
                }
            }

            ZaraIntent.SMS_MESSAGE -> {
                val recipient = pTask.entities.contactName ?: pTask.entities.phoneNumber
                if (recipient.isNullOrBlank()) {
                    val cleanRec = VoiceIntelligenceEngine.extractCleanContactEntity(cleanReply) ?: cleanReply
                    val q = if (tamil) "$cleanRec-க்கு என்ன SMS message அனுப்பணும்?" else "What SMS message should I send to $cleanRec?"
                    VoiceSessionContext.shared.setPendingClarification(
                        pTask.copy(entities = pTask.entities.copy(contactName = cleanRec)),
                        pending.originalUtterance,
                        q,
                        remainingTasks,
                    )
                    replySteps += q
                } else {
                    val smsStep = dispatchSmsPreFill(context, recipient, cleanReply, tamil)
                    replySteps += smsStep.reply
                    smsStep.toolArg?.let { toolArgs += it }
                    recordedContact = recipient
                    recordedApp = "Messages"
                }
            }

            ZaraIntent.SET_ALARM -> {
                val alarmRes = ZaraTamilCommandEngine.trySetAlarmFromUtterance(context, cleanReply.lowercase(Locale.ROOT), tamil)
                replySteps += (alarmRes ?: if (tamil) "சரியான நேரம் சொல்லுங்க, alarm set பண்றேன்." else "Please specify a valid time for the alarm.")
                toolArgs += "set_alarm_clarified"
            }

            else -> {
                val res = ZaraTamilCommandEngine.launchYouTubeQuery(context, cleanReply, tamil)
                replySteps += res
                toolArgs += "youtube_clarified($cleanReply)"
                recordedApp = "YouTube"
            }
        }

        val combined = replySteps.joinToString(" ")
        VoiceSessionContext.shared.recordAssistantTurn(
            text = combined,
            contactName = recordedContact,
            openedApp = recordedApp,
            actionSummary = "clarification_resolved:${pTask.intent.name}",
        )
        return ExecutionOutcome(
            handled = true,
            replyText = combined,
            summaryTitle = pTask.intent.name.lowercase(Locale.ROOT).replace('_', ' ').replaceFirstChar { it.uppercase() },
            providerModel = "native_clarification",
            toolArguments = toolArgs,
            toolResultSummary = combined,
        )
    }

    private fun dispatchSmsPreFill(
        context: Context,
        recipient: String,
        body: String,
        tamil: Boolean,
    ): SingleStepResult {
        val number = ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(recipient)
            ?: ZaraTamilCommandEngine.resolveContactNumber(context, recipient)?.second
        if (number.isNullOrBlank()) {
            val lookup = ZaraTamilCommandEngine.resolveContactLookup(context, recipient)
            val errReply = if (lookup is ZaraTamilCommandEngine.ContactLookupResult.MissingPermission) {
                if (tamil) "Contacts permission இல்ல, அதனால $recipient number எடுக்க முடியல." else "Contacts permission is needed to find $recipient's phone number."
            } else {
                if (tamil) "'$recipient' contact number கிடைக்கல, சரியான பேரு அல்லது number சொல்லுங்க." else "I couldn't find a saved number for '$recipient'."
            }
            return SingleStepResult(
                reply = errReply,
                toolArg = "sms(recipient=$recipient)",
                toolResult = "contact_not_found",
                error = "sms_recipient_not_found",
                recordedContactName = recipient,
            )
        }
        val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.ComposeSms(number, body))
        val reply = if (res.success) {
            if (tamil) "$recipient-க்கு SMS message pre-fill பண்ணி open பண்ணிட்டேன். Send tap பண்ணுங்க." else "Opened SMS composer pre-filled for $recipient. Tap Send to confirm."
        } else {
            res.error ?: if (tamil) "SMS app open பண்ண முடியல." else "Could not open SMS composer."
        }
        return SingleStepResult(
            reply = reply,
            toolArg = "sms(recipient=$recipient,message=<${body.length}c>)",
            toolResult = reply,
            recordedContactName = recipient,
            recordedOpenedApp = "Messages",
        )
    }

    private fun requiresDeviceAction(understanding: VoiceUnderstanding): Boolean =
        understanding.subTasks.any {
            it.intent !in setOf(
                ZaraIntent.CONVERSATION,
                ZaraIntent.QUESTION_ANSWER,
                ZaraIntent.GREETING_THANKS,
                ZaraIntent.CREATOR_IDENTITY,
                ZaraIntent.TIME_DATE,
                ZaraIntent.RECOMMEND_MUSIC,
            )
        }

    private fun shouldDelegateWholePlanToAgentCore(understanding: VoiceUnderstanding): Boolean {
        if (understanding.subTasks.isEmpty()) return true
        return understanding.subTasks.any {
            it.intent == ZaraIntent.SCREEN_AUTOMATION ||
                it.intent == ZaraIntent.CALENDAR_EVENT ||
                it.intent == ZaraIntent.REMINDER ||
                it.intent == ZaraIntent.WEB_SEARCH ||
                it.intent == ZaraIntent.UNKNOWN
        }
    }

    internal fun buildContextSummaryForPrompt(snapshot: VoiceSessionContext.ContextSnapshot): String = buildList {
        snapshot.lastUserUtterance?.let { add("Last user utterance: \"${it.take(140)}\"") }
        snapshot.lastAssistantReply?.let { add("Last Zara reply: \"${it.take(220)}\"") }
        snapshot.lastRecommendedSong?.let { add("Last recommended/played song: \"$it\"") }
        snapshot.lastSearchQuery?.let { add("Last search query: \"$it\"") }
        snapshot.lastContactName?.let { add("Last contact: \"$it\"") }
        snapshot.lastOpenedApp?.let { add("Last opened app: \"$it\"") }
        snapshot.lastActionSummary?.let { add("Last action: $it") }
    }.joinToString(" | ")

    private fun buildContextAugmentedUserInput(
        clause: String,
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
    ): String {
        val summary = buildContextSummaryForPrompt(snapshot)
        return if (summary.isNotBlank() && understanding.language != SpokenLanguage.ENGLISH) {
            clause
        } else {
            clause
        }
    }

    private fun buildAgentPromptWithContext(
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
    ): String {
        val base = understanding.finalTranscript.trim()
        val summary = buildContextSummaryForPrompt(snapshot)
        if (summary.isBlank()) return base
        // Only enrich AgentCore if there's an implicit reference or multi-turn question
        val lower = base.lowercase(Locale.ROOT)
        val hasRef = VoiceIntelligenceEngine.containsMediaPronoun(base) ||
            lower.contains("purinjucha") ||
            lower.contains("earlier") ||
            lower.contains("munnadi") ||
            lower.contains("same") ||
            lower.contains("அதையே")
        return if (hasRef) {
            "$base\n\n[Active voice session context: $summary]"
        } else {
            base
        }
    }

    private fun resolveActiveBrainLabel(context: Context): String = runCatching {
        val b = BrainChat.resolve(context)
        if (b != null) "${b.endpoint.id}/${b.modelId}" else "no_brain_configured"
    }.getOrDefault("unknown")
}
