package com.aura.aura_ui.zara

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.hitl.AskUserAnswer
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.agent.memory.PiiFirewall
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.mcp.AppRestrictedApps
import com.aura.aura_ui.mcp.bridge.AppContactsBridge
import com.aura.aura_ui.mcp.bridge.AppMediaBridge
import com.aura.aura_ui.mcp.bridge.AppNotificationBridge
import com.aura.aura_ui.mcp.bridge.AppSystemIntentBridge
import com.aura.mcp.bridge.MediaCommand
import com.aura.mcp.bridge.SpecialAccessState
import com.aura.mcp.bridge.SystemIntentSpec
import com.aura.mcp.tools.NotificationDigest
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
        val agentContextNote: String? = null,
        val providerModel: String = "native_zara",
        val toolArguments: List<String> = emptyList(),
        val toolResultSummary: String = "",
        val responseStatus: String = "ok",
        val errors: List<String> = emptyList(),
        val aiInputSummary: String = "",
        val executionStatus: ExecutionStatus = ExecutionStatus.COMPLETED,
        val stepReports: List<VerifiedStepResult> = emptyList(),
    )

    internal data class DeferredUiPartition(
        val immediateSafeTasks: List<VoiceSubTask>,
        val deferredUiTasks: List<VoiceSubTask>,
    )

    private val FOREGROUND_UI_INTENTS = setOf(
        ZaraIntent.WIFI_CONTROL,
        ZaraIntent.BLUETOOTH_CONTROL,
        ZaraIntent.OPEN_APPLICATION,
        ZaraIntent.DEVICE_SETTINGS,
        ZaraIntent.YOUTUBE_SEARCH,
        ZaraIntent.YOUTUBE_PLAY,
        ZaraIntent.VIDEO_PLAY,
        ZaraIntent.VIDEO_CONTINUE,
        ZaraIntent.WHATSAPP_MESSAGE,
        ZaraIntent.SMS_MESSAGE,
        ZaraIntent.PHONE_CALL,
        ZaraIntent.NAVIGATION,
        ZaraIntent.SET_ALARM,
        ZaraIntent.SET_TIMER,
    )

    private val DEFERRED_UI_CONTINUE_WORDS = setOf(
        "done", "next", "ok", "okay", "continue", "proceed",
        "seri", "sari", "ready", "finished", "panniyaachu", "panniten", "mudinchiduchu",
        "முடிஞ்சது", "முடிச்சிட்டேன்", "அடுத்து", "தொடரு", "சரி", "பண்ணு",
    )

    internal fun requiresForegroundUi(task: VoiceSubTask): Boolean = task.intent in FOREGROUND_UI_INTENTS

    internal fun partitionDeferredUiTasks(tail: List<VoiceSubTask>): DeferredUiPartition {
        val immediate = mutableListOf<VoiceSubTask>()
        val deferred = mutableListOf<VoiceSubTask>()
        for (item in tail) {
            if (requiresForegroundUi(item)) deferred += item else immediate += item
        }
        return DeferredUiPartition(immediateSafeTasks = immediate, deferredUiTasks = deferred)
    }

    internal fun stripTrailingQuoteParticle(text: String): String =
        text.trim()
            .replace(Regex("(?i)(?:\\s+(?:nu|endru|னு|என்று)|(?<=\\u0BCD)\\u0BA9\\u0BC1)[.!?,]*$"), "")
            .trim()
            .trim('"', '“', '”', '\'', '‘', '’')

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
        val contextNote = buildContextSummaryForPrompt(snapshot).takeIf { it.isNotBlank() }

        // Preserve Chat UI screen handoffs directly into AgentCore without regex interception.
        if (source == "hand_off") {
            return ExecutionOutcome(
                handled = false,
                shouldDelegateToAgentCore = true,
                agentPromptOverride = null,
                agentContextNote = contextNote,
                providerModel = resolveActiveBrainLabel(context),
                aiInputSummary = rawText.take(140),
            )
        }

        val cleanNormalized = understanding.normalizedText.ifBlank { rawText }.trim()
        val cleanLower = cleanNormalized.lowercase(Locale.ROOT)

        // 0. Pending multi-contact call disambiguation ("2", "Hari Amma", "cancel")
        if (ZaraConfigStore.isDirectCommandsEnabled(context)) {
            ZaraTamilCommandEngine.tryResolvePendingCall(
                context = context,
                clean = cleanNormalized,
                lower = cleanLower,
                tamil = tamil,
                onBeforeCall = onBeforeCall,
            )?.let { pendingCall ->
                val remainingAfterCall = if (
                    VoiceSessionContext.shared.peekPendingClarification()?.task?.intent == ZaraIntent.PHONE_CALL
                ) {
                    VoiceSessionContext.shared.consumePendingClarification()?.second.orEmpty()
                } else {
                    emptyList()
                }
                VoiceSessionContext.shared.recordUserTurn(cleanNormalized, ZaraIntent.PHONE_CALL.name)
                if (pendingCall.errorCode == null && !pendingCall.awaitingDisambiguation && remainingAfterCall.isNotEmpty()) {
                    return runOrderedTasks(
                        context = context,
                        orderedTasks = remainingAfterCall,
                        understanding = understanding,
                        snapshot = snapshot,
                        tamil = tamil,
                        isActiveConversation = isActiveConversation,
                        initialReplies = listOf(pendingCall.replyText),
                        initialToolArgs = listOf("resolve_pending_call"),
                        initialToolResults = listOf(pendingCall.replyText),
                        initialDidPlaceCall = pendingCall.didPlaceCall,
                        initialProviderModel = "native_call_resolver",
                        onBeforeCall = onBeforeCall,
                        onStreamSentence = onStreamSentence,
                    )
                }
                VoiceSessionContext.shared.recordAssistantTurn(
                    text = pendingCall.replyText,
                    actionSummary = "Pending call resolved",
                )
                return ExecutionOutcome(
                    handled = true,
                    replyText = pendingCall.replyText,
                    summaryTitle = "Call",
                    didPlaceCall = pendingCall.didPlaceCall && remainingAfterCall.isEmpty(),
                    providerModel = "native_call_resolver",
                    toolArguments = listOf("resolve_pending_call"),
                    toolResultSummary = pendingCall.replyText,
                    responseStatus = if (pendingCall.errorCode == null) "ok" else "partial_or_error",
                    errors = listOfNotNull(pendingCall.errorCode),
                )
            }
        }

        // 1. Pending clarification slot resolution (e.g., WhatsApp/SMS body or alarm time)
        VoiceSessionContext.shared.consumePendingClarification()?.let { (pending, remaining) ->
            val cleanReplyBare = cleanLower.trimEnd('.', '!', '?', ',')
            val cancelWords = setOf(
                "cancel", "stop", "vendam", "venam", "venda", "leave it",
                "nevermind", "never mind", "drop it", "forget it",
                "no", "illa", "illai",
                "வேண்டாம்", "வேணாம்", "நிறுத்து", "இல்ல", "இல்லை", "போதும்",
            )
            if (cleanReplyBare in cancelWords) {
                val cancelReply = if (tamil) "சரி, cancel பண்ணிட்டேன்." else "Okay, cancelled that request."
                VoiceSessionContext.shared.recordUserTurn(cleanNormalized, "CANCEL")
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

            // When waiting for the body of a message, treat non-cancel replies as the message body
            // unless the user explicitly issued an unmistakable device command (alarm/timer/toggles/standby).
            val waitingForMessageBody = (pending.task.intent == ZaraIntent.WHATSAPP_MESSAGE ||
                pending.task.intent == ZaraIntent.SMS_MESSAGE) &&
                pending.task.entities.otherEntities["deferred_ui_continuation"] != "true" &&
                (!pending.task.entities.contactName.isNullOrBlank() || !pending.task.entities.phoneNumber.isNullOrBlank()) &&
                pending.task.entities.messageContent.isNullOrBlank()

            val waitingForUiContinuation =
                pending.task.entities.otherEntities["deferred_ui_continuation"] == "true"

            val hardDeviceSwitchIntents = setOf(
                ZaraIntent.SET_ALARM,
                ZaraIntent.SET_TIMER,
                ZaraIntent.BLUETOOTH_CONTROL,
                ZaraIntent.WIFI_CONTROL,
                ZaraIntent.FLASHLIGHT_CONTROL,
                ZaraIntent.STANDBY,
            )
            val mediaGroup = setOf(
                ZaraIntent.YOUTUBE_SEARCH,
                ZaraIntent.YOUTUBE_PLAY,
                ZaraIntent.MUSIC_PLAYBACK,
                ZaraIntent.VIDEO_PLAY,
                ZaraIntent.VIDEO_CONTINUE,
            )
            val messagingGroup = setOf(
                ZaraIntent.WHATSAPP_MESSAGE,
                ZaraIntent.SMS_MESSAGE,
                ZaraIntent.CONTACT_LOOKUP,
            )
            val compatibleIntent = understanding.intent == pending.task.intent ||
                (pending.task.intent in mediaGroup && understanding.intent in mediaGroup) ||
                (pending.task.intent in messagingGroup && understanding.intent in messagingGroup)

            val switchedIntent = when {
                waitingForUiContinuation -> {
                    val explicitlyContinues = cleanReplyBare in DEFERRED_UI_CONTINUE_WORDS ||
                        listOf("done", "next", "mudinch", "panniten", "finished", "அடுத்து", "முடி")
                            .any { cleanReplyBare.contains(it) }
                    !explicitlyContinues
                }
                waitingForMessageBody -> understanding.intent in hardDeviceSwitchIntents
                else -> understanding.intent !in setOf(
                    ZaraIntent.CONVERSATION,
                    ZaraIntent.QUESTION_ANSWER,
                    ZaraIntent.UNKNOWN,
                ) && !compatibleIntent
            }

            if (!switchedIntent) {
                return resolvePendingClarificationTurn(
                    context = context,
                    pending = pending,
                    remainingTasks = remaining,
                    userReply = cleanNormalized,
                    understanding = understanding,
                    isActiveConversation = isActiveConversation,
                    tamil = tamil,
                    onBeforeCall = onBeforeCall,
                    onStreamSentence = onStreamSentence,
                )
            }
        }

        // 2. Determine whether to delegate to Koog/MCP AgentCore (screen automation, web search,
        // calendar events, reminders, or disabled direct commands).
        if (!ZaraConfigStore.isDirectCommandsEnabled(context) && requiresDeviceAction(understanding)) {
            return ExecutionOutcome(
                handled = false,
                shouldDelegateToAgentCore = true,
                agentPromptOverride = null,
                agentContextNote = contextNote,
                providerModel = resolveActiveBrainLabel(context),
                aiInputSummary = rawText.take(120),
            )
        }

        if (shouldDelegateWholePlanToAgentCore(understanding)) {
            VoiceSessionContext.shared.recordUserTurn(rawText, understanding.intent.name)
            return ExecutionOutcome(
                handled = false,
                shouldDelegateToAgentCore = true,
                agentPromptOverride = null,
                agentContextNote = contextNote,
                providerModel = resolveActiveBrainLabel(context),
                aiInputSummary = buildAgentPromptWithContext(understanding, snapshot).take(160),
            )
        }

        // 3. Execute all planned subTasks sequentially in `taskOrder`
        VoiceSessionContext.shared.recordUserTurn(rawText, understanding.intent.name)

        val orderedTasks = understanding.taskOrder.mapNotNull { orderId ->
            understanding.subTasks.firstOrNull { it.order == orderId }
        }.ifEmpty { understanding.subTasks }

        return runOrderedTasks(
            context = context,
            orderedTasks = orderedTasks,
            understanding = understanding,
            snapshot = snapshot,
            tamil = tamil,
            isActiveConversation = isActiveConversation,
            onBeforeCall = onBeforeCall,
            onStreamSentence = onStreamSentence,
        )
    }

    private suspend fun runOrderedTasks(
        context: Context,
        orderedTasks: List<VoiceSubTask>,
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamil: Boolean,
        isActiveConversation: Boolean,
        initialReplies: List<String> = emptyList(),
        initialToolArgs: List<String> = emptyList(),
        initialToolResults: List<String> = emptyList(),
        initialErrors: List<String> = emptyList(),
        initialProducedSongTitle: String? = null,
        initialProducedArtist: String? = null,
        initialSearchQuery: String? = null,
        initialContactName: String? = null,
        initialOpenedApp: String? = null,
        initialDidPlaceCall: Boolean = false,
        initialProviderModel: String? = null,
        onBeforeCall: (() -> Unit)? = null,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)? = null,
    ): ExecutionOutcome {
        val contextNote = buildContextSummaryForPrompt(snapshot).takeIf { it.isNotBlank() }
        val stepReplies = initialReplies.toMutableList()
        val toolArgs = initialToolArgs.toMutableList()
        val toolResults = initialToolResults.toMutableList()
        val errors = initialErrors.toMutableList()
        val stepReports = mutableListOf<VerifiedStepResult>()
        var providerModel = initialProviderModel ?: "native_zara"
        var didPlaceCall = initialDidPlaceCall
        var didEnterStandby = false
        var streamedViaTts = false
        var aiInputSummary = understanding.normalizedText.take(140)

        var lastProducedSongTitle: String? = initialProducedSongTitle
        var lastProducedArtist: String? = initialProducedArtist
        var recordedSearchQuery: String? = initialSearchQuery
        var recordedContactName: String? = initialContactName
        var recordedOpenedApp: String? = initialOpenedApp
        var recordedVideoQuery: String? = null
        var recordedVideoTitle: String? = null
        var recordedVideoUrl: String? = null
        var recordedMediaApp: String? = null
        var recordedMediaTitle: String? = null

        fun applyStepOutcome(stepTask: VoiceSubTask, stepOutcome: SingleStepResult) {
            if (stepOutcome.reply.isNotBlank()) stepReplies += stepOutcome.reply
            stepOutcome.toolArg?.let { toolArgs += it }
            stepOutcome.toolResult?.let { toolResults += it }
            stepOutcome.error?.let { errors += it }
            stepOutcome.providerModel?.let { providerModel = it }
            stepOutcome.aiInputSummary?.let { aiInputSummary = it }

            stepReports += stepOutcome.stepReport ?: VerifiedStepResult(
                actionId = "${stepTask.intent.name}_${stepTask.order}",
                requestedOperation = stepTask.rawClause,
                selectedTool = stepOutcome.toolArg ?: stepTask.intent.name.lowercase(Locale.ROOT),
                status = when {
                    stepOutcome.pausedForClarification -> ExecutionStatus.WAITING_FOR_USER
                    stepOutcome.error != null -> ExecutionStatus.FAILED
                    else -> ExecutionStatus.COMPLETED
                },
                actualResult = stepOutcome.reply,
                verificationStatus = stepOutcome.toolResult ?: "executed",
                errorDetails = stepOutcome.error,
                userInteractionRequired = stepOutcome.pausedForClarification,
            )

            if (stepOutcome.didPlaceCall) didPlaceCall = true
            if (stepOutcome.didEnterStandby) didEnterStandby = true
            if (stepOutcome.streamedViaTts) streamedViaTts = true
            stepOutcome.producedSongTitle?.let { lastProducedSongTitle = it }
            stepOutcome.producedArtist?.let { lastProducedArtist = it }
            stepOutcome.recordedSearchQuery?.let { recordedSearchQuery = it }
            stepOutcome.recordedContactName?.let { recordedContactName = it }
            stepOutcome.recordedOpenedApp?.let { recordedOpenedApp = it }
            stepOutcome.recordedVideoQuery?.let { recordedVideoQuery = it }
            stepOutcome.recordedVideoTitle?.let { recordedVideoTitle = it }
            stepOutcome.recordedVideoUrl?.let { recordedVideoUrl = it }
            stepOutcome.recordedMediaApp?.let { recordedMediaApp = it }
            stepOutcome.recordedMediaTitle?.let { recordedMediaTitle = it }
        }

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
                onStreamSentence = if (orderedTasks.size == 1 && initialReplies.isEmpty()) onStreamSentence else null,
            )

            if (stepOutcome.shouldDelegateToAgentCore) {
                val completedReplies = stepReplies.map { it.trim() }.filter { it.isNotBlank() }
                val remainingClauses = orderedTasks.drop(index).joinToString("; then ") { it.rawClause.trim() }
                val promptOverride = if (index > 0 || initialReplies.isNotEmpty()) {
                    buildString {
                        if (completedReplies.isNotEmpty()) {
                            append("[Already completed earlier steps: ")
                            append(completedReplies.joinToString(" "))
                            append(" — Do NOT repeat completed steps.]\n")
                        }
                        append(remainingClauses.ifBlank { understanding.finalTranscript.trim() })
                    }
                } else {
                    null
                }
                val mergedContextNote = listOfNotNull(
                    contextNote,
                    completedReplies.takeIf { it.isNotEmpty() }?.let { "Completed prior steps: ${it.joinToString(" | ")}" },
                ).joinToString(" | ").ifBlank { null }
                return ExecutionOutcome(
                    handled = false,
                    shouldDelegateToAgentCore = true,
                    agentPromptOverride = promptOverride,
                    agentContextNote = mergedContextNote,
                    providerModel = resolveActiveBrainLabel(context),
                    toolArguments = toolArgs,
                    aiInputSummary = (promptOverride ?: buildAgentPromptWithContext(understanding, snapshot)).take(160),
                )
            }

            applyStepOutcome(task, stepOutcome)

            if (stepOutcome.pausedForClarification) {
                // Remaining follow-up tasks (if any) are stored with the pending clarification.
                break
            }

            if (stepOutcome.defersRemainingUiTasks) {
                val partition = partitionDeferredUiTasks(orderedTasks.drop(index + 1))
                if (partition.deferredUiTasks.isNotEmpty()) {
                    for (safeTask in partition.immediateSafeTasks) {
                        if (didEnterStandby) break
                        val safeOutcome = executeSingleTask(
                            context = context,
                            task = safeTask,
                            understanding = understanding,
                            snapshot = snapshot,
                            tamil = tamil,
                            isActiveConversation = isActiveConversation,
                            priorProducedSongTitle = lastProducedSongTitle,
                            remainingTasks = emptyList(),
                            onBeforeCall = null,
                            onStreamSentence = null,
                        )
                        applyStepOutcome(safeTask, safeOutcome)
                    }
                    for (deferredTask in partition.deferredUiTasks) {
                        stepReports += VerifiedStepResult(
                            actionId = "${deferredTask.intent.name}_${deferredTask.order}",
                            requestedOperation = deferredTask.rawClause,
                            selectedTool = deferredTask.intent.name.lowercase(Locale.ROOT),
                            status = ExecutionStatus.PLANNED,
                            actualResult = "Deferred until active interactive settings panel completes",
                            verificationStatus = "deferred_until_current_ui_done",
                            userInteractionRequired = true,
                        )
                        toolArgs += "${deferredTask.intent.name.lowercase(Locale.ROOT)}(deferred)"
                        toolResults += "deferred_planned"
                    }
                    val firstDeferred = partition.deferredUiTasks.first()
                    val deferredPrompt = if (tamil) {
                        "இப்ப open பண்ணின screen-ல toggle பண்ணின பிறகு 'next' அல்லது 'done' சொல்லுங்க, அடுத்த step-க்கு போலாம்."
                    } else {
                        "After completing that panel, say 'next' or 'done' to continue with the remaining step."
                    }
                    VoiceSessionContext.shared.setPendingClarification(
                        task = firstDeferred.copy(
                            entities = firstDeferred.entities.copy(
                                otherEntities = firstDeferred.entities.otherEntities + ("deferred_ui_continuation" to "true"),
                            ),
                        ),
                        originalUtterance = understanding.originalTranscript,
                        question = deferredPrompt,
                        remainingTasks = partition.deferredUiTasks.drop(1),
                    )
                    stepReplies += deferredPrompt
                    break
                }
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
            actionSummary = orderedTasks.joinToString(" -> ") { it.action }
                .ifBlank { initialToolArgs.joinToString(" -> ") },
            videoQuery = recordedVideoQuery,
            videoTitle = recordedVideoTitle,
            videoUrl = recordedVideoUrl,
            mediaApp = recordedMediaApp,
            mediaTitle = recordedMediaTitle,
        )

        val summaryTitle = when {
            orderedTasks.size > 1 -> "Zara (${orderedTasks.size} steps)"
            else -> orderedTasks.firstOrNull()?.intent?.name
                ?.lowercase(Locale.ROOT)
                ?.replace('_', ' ')
                ?.replaceFirstChar { it.uppercase() }
                ?: "Zara"
        }

        val aggregatedStatus = ZaraExecutionContract.aggregateStatus(stepReports)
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
            responseStatus = if (errors.isEmpty() && aggregatedStatus != ExecutionStatus.PARTIALLY_COMPLETED) {
                "ok"
            } else {
                ZaraExecutionContract.responseStatusLabel(aggregatedStatus)
            },
            errors = errors,
            aiInputSummary = aiInputSummary,
            executionStatus = aggregatedStatus,
            stepReports = stepReports,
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
        val defersRemainingUiTasks: Boolean = false,
        val stepReport: VerifiedStepResult? = null,
        val producedSongTitle: String? = null,
        val producedArtist: String? = null,
        val recordedSearchQuery: String? = null,
        val recordedContactName: String? = null,
        val recordedOpenedApp: String? = null,
        val recordedVideoQuery: String? = null,
        val recordedVideoTitle: String? = null,
        val recordedVideoUrl: String? = null,
        val recordedMediaApp: String? = null,
        val recordedMediaTitle: String? = null,
    )

    private fun hardwareActionToStepResult(
        task: VoiceSubTask,
        toolName: String,
        toolArg: String,
        res: ZaraTamilCommandEngine.HardwareActionResult,
    ): SingleStepResult = SingleStepResult(
        reply = res.replyText,
        toolArg = toolArg,
        toolResult = "${res.status.name}:${res.verificationEvidence}",
        error = res.errorCode,
        defersRemainingUiTasks = res.status == ExecutionStatus.WAITING_FOR_USER ||
            res.status == ExecutionStatus.OPENED,
        stepReport = VerifiedStepResult(
            actionId = "${task.intent.name}_${task.order}",
            requestedOperation = task.rawClause,
            selectedTool = toolName,
            status = res.status,
            actualResult = res.replyText,
            verificationStatus = res.verificationEvidence,
            errorDetails = res.errorCode,
            userInteractionRequired = res.userInteractionRequired,
        ),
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
                val summary = buildContextSummaryForPrompt(snapshot).takeIf { it.isNotBlank() }
                val suggestion = VoiceFastBrain.recommendSong(context, clause, historyPairs, summary)
                SingleStepResult(
                    reply = suggestion.spokenReply,
                    toolArg = "recommend_music(query=${clause.take(60)})",
                    toolResult = "recommended=${suggestion.songTitle ?: "unextracted"}",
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

            ZaraIntent.YOUTUBE_SEARCH -> {
                val resolvedQuery = priorProducedSongTitle
                    ?: entities.searchQuery
                    ?: entities.songTitle
                    ?: snapshot.lastVideoQuery
                    ?: snapshot.lastSearchQuery
                if (resolvedQuery.isNullOrBlank()) {
                    val q = if (tamil) "YouTube-ல என்ன search பண்ணணும்னு சொல்லுங்க." else "What would you like me to search on YouTube?"
                    requestClarification(task, understanding, remainingTasks, q, "youtube_search(clarify)")
                } else {
                    val result = ZaraVideoPlaybackEngine.searchYouTubeOnly(context, resolvedQuery, tamil)
                    videoResultToStepResult(
                        toolArg = "${task.action}(query=$resolvedQuery)",
                        result = result,
                        fallbackOpenedApp = "YouTube",
                        markProducedSong = false,
                        failErrorCode = "youtube_search_failed",
                    )
                }
            }

            ZaraIntent.YOUTUBE_PLAY, ZaraIntent.MUSIC_PLAYBACK -> {
                val rawSongOrQuery = entities.songTitle ?: entities.searchQuery
                val resolvedQuery = priorProducedSongTitle
                    ?: rawSongOrQuery
                    ?: if (task.dependsOnOrder != null || VoiceIntelligenceEngine.containsMediaPronoun(clause)) {
                        snapshot.lastRecommendedSong ?: snapshot.lastVideoTitle ?: snapshot.lastVideoQuery ?: snapshot.lastSearchQuery
                    } else {
                        null
                    }

                if (resolvedQuery.isNullOrBlank()) {
                    val q = if (tamil) "எந்த song play பண்ணணும்னு சொல்லுங்க." else "Which song would you like me to play?"
                    requestClarification(task, understanding, remainingTasks, q, "${task.action}(clarification)")
                } else {
                    val result = ZaraVideoPlaybackEngine.playYouTubeQuery(context, resolvedQuery, tamil)
                    videoResultToStepResult(
                        toolArg = "${task.action}(query=$resolvedQuery)",
                        result = result,
                        fallbackOpenedApp = "YouTube",
                        markProducedSong = result.status == ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING || task.intent == ZaraIntent.MUSIC_PLAYBACK,
                        failErrorCode = "youtube_play_failed",
                    )
                }
            }

            ZaraIntent.VIDEO_PLAY -> {
                val videoSource = entities.otherEntities["video_source"]
                val videoRef = entities.otherEntities["video_ref"]
                when {
                    videoSource == "local" -> {
                        val result = ZaraVideoPlaybackEngine.playLocalVideo(
                            context = context,
                            query = entities.searchQuery ?: entities.songTitle,
                            preferredPlayerApp = entities.targetApplication,
                            tamil = tamil,
                        )
                        videoResultToStepResult(
                            toolArg = "video_play_local(app=${entities.targetApplication.orEmpty()},query=${entities.searchQuery.orEmpty()})",
                            result = result,
                            fallbackOpenedApp = result.targetPackage ?: entities.targetApplication ?: "Gallery",
                            markProducedSong = false,
                            failErrorCode = "local_video_play_failed",
                        )
                    }

                    videoRef == "context_or_screen" -> {
                        if (!priorProducedSongTitle.isNullOrBlank()) {
                            val result = ZaraVideoPlaybackEngine.playYouTubeQuery(context, priorProducedSongTitle, tamil)
                            videoResultToStepResult(
                                toolArg = "video_play_prior(query=$priorProducedSongTitle)",
                                result = result,
                                fallbackOpenedApp = "YouTube",
                                markProducedSong = false,
                                failErrorCode = "video_play_failed",
                            )
                        } else {
                            val result = ZaraVideoPlaybackEngine.playCurrentOrReferencedVideo(context, snapshot, tamil)
                            if (result.needsClarification) {
                                requestClarification(task, understanding, remainingTasks, result.replyText, "video_play(clarify_referenced)")
                            } else {
                                videoResultToStepResult(
                                    toolArg = "video_play_referenced(query=${result.query.orEmpty()})",
                                    result = result,
                                    fallbackOpenedApp = result.targetPackage ?: "YouTube",
                                    markProducedSong = false,
                                    failErrorCode = "video_play_failed",
                                )
                            }
                        }
                    }

                    else -> {
                        val query = priorProducedSongTitle ?: entities.searchQuery ?: entities.songTitle
                        if (query.isNullOrBlank()) {
                            val q = if (tamil) "எந்த video play பண்ணணும்னு சொல்லுங்க." else "Which video would you like me to play?"
                            requestClarification(task, understanding, remainingTasks, q, "video_play(clarify_query)")
                        } else {
                            val result = ZaraVideoPlaybackEngine.playYouTubeQuery(context, query, tamil)
                            videoResultToStepResult(
                                toolArg = "${task.action}(query=$query)",
                                result = result,
                                fallbackOpenedApp = result.targetPackage ?: "YouTube",
                                markProducedSong = false,
                                failErrorCode = "video_play_failed",
                            )
                        }
                    }
                }
            }

            ZaraIntent.VIDEO_CONTINUE -> {
                val result = ZaraVideoPlaybackEngine.continuePreviousVideo(context, snapshot, tamil)
                if (result.needsClarification) {
                    requestClarification(task, understanding, remainingTasks, result.replyText, "video_continue(no_previous)")
                } else {
                    videoResultToStepResult(
                        toolArg = "video_continue(query=${result.query.orEmpty()})",
                        result = result,
                        fallbackOpenedApp = result.targetPackage ?: "YouTube",
                        markProducedSong = false,
                        failErrorCode = "video_continue_failed",
                    )
                }
            }

            ZaraIntent.OPEN_APPLICATION, ZaraIntent.DEVICE_SETTINGS -> {
                val targetApp = entities.targetApplication
                    ?: if (task.intent == ZaraIntent.DEVICE_SETTINGS) "Settings" else null
                if (targetApp.isNullOrBlank()) {
                    val q = if (tamil) "எந்த app open பண்ணணும்னு சொல்லுங்க." else "Which app would you like me to open?"
                    requestClarification(task, understanding, remainingTasks, q, "open_app(missing_name)")
                } else if (targetApp.equals("YouTube", ignoreCase = true) && task.intent == ZaraIntent.OPEN_APPLICATION) {
                    val res = ZaraTamilCommandEngine.launchYouTubeHome(context, tamil)
                    val blockedOrFailed = res.contains("Could not open", ignoreCase = true) || res.contains("முடியல")
                    SingleStepResult(
                        reply = res,
                        toolArg = "open_app(YouTube)",
                        toolResult = res,
                        recordedOpenedApp = if (!blockedOrFailed) "YouTube" else null,
                        error = if (blockedOrFailed) "app_launch_failed:YouTube" else null,
                    )
                } else {
                    val launched = ZaraTamilCommandEngine.launchInstalledAppByName(context, targetApp, tamil)
                    if (launched != null) {
                        val blocked = launched.contains("security policy", ignoreCase = true) ||
                            launched.contains("Security policy")
                        val failed = launched.contains("Could not open", ignoreCase = true) ||
                            launched.contains("முடியல")
                        SingleStepResult(
                            reply = launched,
                            toolArg = "open_app($targetApp)",
                            toolResult = launched,
                            recordedOpenedApp = if (!blocked && !failed) targetApp else null,
                            error = when {
                                blocked -> "policy_blocked:$targetApp"
                                failed -> "app_launch_failed:$targetApp"
                                else -> null
                            },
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
                if (resolvedContact.isNullOrBlank() && entities.phoneNumber.isNullOrBlank() && task.clarificationRequired) {
                    val q = understanding.clarificationQuestion?.takeIf { understanding.subTasks.size == 1 }
                        ?: if (tamil) "யாருக்கு அல்லது எந்த number-க்கு call பண்ணணும்?" else "Who would you like to call?"
                    requestClarification(task, understanding, remainingTasks, q, "phone_call(clarify_target)")
                } else {
                    val res = ZaraTamilCommandEngine.executeCallByEntities(
                        context = context,
                        contactName = resolvedContact,
                        phoneNumber = entities.phoneNumber,
                        rawClause = clause,
                        tamil = tamil,
                        onBeforeCall = if (remainingTasks.isEmpty()) onBeforeCall else null,
                    )
                    if (res.awaitingDisambiguation) {
                        VoiceSessionContext.shared.setPendingClarification(
                            task = task.copy(entities = entities.copy(contactName = resolvedContact)),
                            originalUtterance = understanding.originalTranscript,
                            question = res.replyText,
                            remainingTasks = remainingTasks,
                        )
                    }
                    val callStatus = when {
                        res.errorCode == "missing_contacts_permission" -> ExecutionStatus.WAITING_FOR_PERMISSION
                        res.awaitingDisambiguation -> ExecutionStatus.WAITING_FOR_USER
                        res.didPlaceCall -> ExecutionStatus.COMPLETED
                        res.didOpenDialer -> ExecutionStatus.OPENED
                        else -> ExecutionStatus.FAILED
                    }
                    SingleStepResult(
                        reply = res.replyText,
                        toolArg = "phone_call(contact=${resolvedContact.orEmpty()},number=${if (entities.phoneNumber != null) "<number>" else ""})",
                        toolResult = if (res.didOpenDialer && !res.didPlaceCall) "dialer_opened: ${res.replyText}" else res.replyText,
                        error = res.errorCode,
                        didPlaceCall = res.didPlaceCall && remainingTasks.isEmpty(),
                        pausedForClarification = res.awaitingDisambiguation,
                        recordedContactName = resolvedContact,
                        stepReport = VerifiedStepResult(
                            actionId = "${task.intent.name}_${task.order}",
                            requestedOperation = clause,
                            selectedTool = "zara_call",
                            status = callStatus,
                            actualResult = res.replyText,
                            verificationStatus = when (callStatus) {
                                ExecutionStatus.COMPLETED -> "call_placed_via_action_call"
                                ExecutionStatus.OPENED -> "dialer_opened_user_confirm_required"
                                ExecutionStatus.WAITING_FOR_USER -> "contact_disambiguation_pending"
                                ExecutionStatus.WAITING_FOR_PERMISSION -> "contacts_permission_missing"
                                else -> "call_failed"
                            },
                            errorDetails = res.errorCode,
                            userInteractionRequired = callStatus == ExecutionStatus.OPENED ||
                                callStatus == ExecutionStatus.WAITING_FOR_USER ||
                                callStatus == ExecutionStatus.WAITING_FOR_PERMISSION,
                        ),
                    )
                }
            }

            ZaraIntent.CONTACT_LOOKUP -> {
                val name = entities.contactName
                if (name.isNullOrBlank()) {
                    val q = if (tamil) "யாரோட contact number பார்க்கணும்?" else "Which contact would you like me to look up?"
                    requestClarification(task, understanding, remainingTasks, q, "contact_lookup(missing_name)")
                } else {
                    val res = ZaraTamilCommandEngine.resolveMessagingRecipient(context, name, understanding.originalTranscript)
                    var lookupError: String? = null
                    var resolvedRecord: String? = null
                    val lookupStatus: ExecutionStatus
                    val reply = when (res) {
                        is ZaraTamilCommandEngine.ContactLookupResult.ExactUnique -> {
                            resolvedRecord = res.displayName
                            lookupStatus = ExecutionStatus.VERIFIED
                            if (tamil) "${res.displayName} contact கிடைச்சது: ${res.number}." else "Found ${res.displayName}: ${res.number}."
                        }
                        is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous -> {
                            resolvedRecord = name
                            lookupStatus = ExecutionStatus.WAITING_FOR_USER
                            val names = res.candidates.take(4).joinToString(", ") { it.first }
                            if (tamil) "பல contacts கிடைச்சிருக்கு: $names." else "Multiple matching contacts found: $names."
                        }
                        ZaraTamilCommandEngine.ContactLookupResult.MissingPermission -> {
                            lookupError = "missing_contacts_permission"
                            lookupStatus = ExecutionStatus.WAITING_FOR_PERMISSION
                            if (tamil) "Contacts access permission இல்ல. Contacts permission allow பண்ணுங்க." else "Contacts permission is needed to look up saved contacts."
                        }
                        ZaraTamilCommandEngine.ContactLookupResult.NotFound -> {
                            lookupError = "contact_not_found"
                            lookupStatus = ExecutionStatus.FAILED
                            if (tamil) "'$name' பெயர்ல saved contact எதுவும் கிடைக்கல." else "No saved contact matched '$name'."
                        }
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "contact_lookup(name=$name)",
                        toolResult = reply,
                        error = lookupError,
                        recordedContactName = resolvedRecord,
                        stepReport = VerifiedStepResult(
                            actionId = "${task.intent.name}_${task.order}",
                            requestedOperation = clause,
                            selectedTool = "contact_resolver",
                            status = lookupStatus,
                            actualResult = reply,
                            verificationStatus = "contact_lookup_${lookupStatus.name.lowercase(Locale.ROOT)}",
                            errorDetails = lookupError,
                            userInteractionRequired = lookupStatus == ExecutionStatus.WAITING_FOR_USER ||
                                lookupStatus == ExecutionStatus.WAITING_FOR_PERMISSION,
                        ),
                    )
                }
            }

            ZaraIntent.WHATSAPP_MESSAGE -> resolveOrClarifyMessagingStep(
                context = context,
                task = task,
                understanding = understanding,
                remainingTasks = remainingTasks,
                tamil = tamil,
                isWhatsApp = true,
            )

            ZaraIntent.SMS_MESSAGE -> resolveOrClarifyMessagingStep(
                context = context,
                task = task,
                understanding = understanding,
                remainingTasks = remainingTasks,
                tamil = tamil,
                isWhatsApp = false,
            )

            ZaraIntent.BLUETOOTH_CONTROL -> {
                val res = ZaraTamilCommandEngine.executeBluetoothControl(context, entities.settingAction, tamil)
                hardwareActionToStepResult(
                    task = task,
                    toolName = "zara_bluetooth",
                    toolArg = "bluetooth_control(action=${entities.settingAction ?: "open"})",
                    res = res,
                )
            }

            ZaraIntent.WIFI_CONTROL -> {
                val res = ZaraTamilCommandEngine.executeWifiControl(context, entities.settingAction, tamil)
                hardwareActionToStepResult(
                    task = task,
                    toolName = "zara_wifi",
                    toolArg = "wifi_control(action=${entities.settingAction ?: "open"})",
                    res = res,
                )
            }

            ZaraIntent.FLASHLIGHT_CONTROL -> {
                val on = entities.settingAction != "off"
                val res = ZaraTamilCommandEngine.toggleFlashlightVerified(context, on, tamil)
                hardwareActionToStepResult(
                    task = task,
                    toolName = "zara_flashlight",
                    toolArg = "flashlight(on=$on)",
                    res = res,
                )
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
                    // Never pass date words ("tomorrow"/"today") as AlarmClock.EXTRA_MESSAGE alarm label
                    val direct = ZaraTamilCommandEngine.setAlarmFromParsed(context, hour, minute, tamil, label = null)
                    val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
                    val nextAlarm = if (direct != null) AppSystemIntentBridge(context).nextAlarm() else null
                    val reply = if (direct != null) {
                        val datePrefix = entities.date?.takeIf { it.isNotBlank() }?.let { "$it " } ?: ""
                        if (tamil) {
                            "${datePrefix}$hhmm-க்கு alarm set பண்ணிட்டேன்."
                        } else {
                            "Alarm set for ${datePrefix}$hhmm."
                        }
                    } else {
                        if (tamil) "Alarm app open பண்ண முடியல." else "Could not open the Clock app to set the alarm."
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "set_alarm(hour=$hour,minute=$minute,date=${entities.date.orEmpty()})",
                        toolResult = if (nextAlarm != null) "$reply [next_alarm=$nextAlarm]" else reply,
                        error = if (direct == null) "alarm_intent_failed" else null,
                    )
                }
            }

            ZaraIntent.SET_TIMER -> {
                val secs = entities.durationSeconds
                if (secs == null || secs <= 0) {
                    val q = if (tamil) "எவ்வளவு நேரத்துக்கு timer set பண்ணணும்?" else "How long should I set the timer for?"
                    requestClarification(task, understanding, remainingTasks, q, "set_timer(clarify_duration)")
                } else {
                    val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.SetTimer(secs, null))
                    val reply = if (res.success) {
                        if (tamil) "$secs விநாடி timer set பண்ணிட்டேன்." else "Timer set for $secs seconds."
                    } else {
                        res.error ?: if (tamil) "Timer set பண்ண முடியல." else "Could not set timer."
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "set_timer(seconds=$secs)",
                        toolResult = reply,
                        error = if (res.success) null else "set_timer_failed",
                    )
                }
            }

            ZaraIntent.SHOW_ALARMS -> {
                val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.ShowAlarms)
                val reply = if (res.success) {
                    if (tamil) "Alarms open பண்ணிட்டேன்." else "Opened your alarms."
                } else {
                    res.error ?: if (tamil) "Alarms open பண்ண முடியல." else "Could not open alarms."
                }
                SingleStepResult(
                    reply = reply,
                    toolArg = "show_alarms",
                    toolResult = reply,
                    error = if (res.success) null else "show_alarms_failed",
                )
            }

            ZaraIntent.NAVIGATION -> {
                val dest = entities.location
                if (dest.isNullOrBlank()) {
                    val q = if (tamil) "எந்த இடத்துக்கு route போடணும்?" else "Where would you like to navigate?"
                    requestClarification(task, understanding, remainingTasks, q, "navigate(missing_destination)")
                } else {
                    val res = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.Navigate(dest, null))
                    val reply = if (res.success) {
                        if (tamil) "$dest-க்கு navigation start பண்றேன்." else "Starting navigation to $dest."
                    } else {
                        res.error ?: if (tamil) "Maps open பண்ண முடியல." else "Could not open Maps for navigation."
                    }
                    SingleStepResult(
                        reply = reply,
                        toolArg = "navigate(dest=$dest)",
                        toolResult = reply,
                        error = if (res.success) null else "navigation_failed",
                        recordedOpenedApp = if (res.success) "Maps" else null,
                    )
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
                    SingleStepResult(
                        reply = reply,
                        toolArg = "media_control(${cmd.name})",
                        toolResult = reply,
                        error = if (res.success) null else "media_control_failed",
                    )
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
                    SingleStepResult(
                        reply = msg,
                        toolArg = "notifications_read(disabled)",
                        toolResult = "permission_required",
                        error = "notification_access_disabled",
                    )
                } else {
                    val items = bridge.activeNotifications()
                    val restrictedApps = AppRestrictedApps.get(context)
                    val policyFiltered = NotificationDigest.select(
                        snapshots = items,
                        includeOngoing = false,
                        packageFilter = null,
                        limit = 6,
                        isBlocked = { pkg ->
                            NotificationDigest.isSensitivePackage(pkg) || restrictedApps.contains(pkg)
                        },
                    )
                    val safeItems = policyFiltered.filter { n ->
                        val body = "${n.title.orEmpty()} ${n.text.orEmpty()}"
                        !PiiFirewall.isLikelySensitive(body) &&
                            !body.contains("otp", ignoreCase = true) &&
                            !body.contains("verification code", ignoreCase = true) &&
                            !body.contains("password", ignoreCase = true)
                    }.take(4)
                    val reply = if (items.isEmpty()) {
                        if (tamil) "இப்போ notifications எதுவும் இல்ல." else "You have no active notifications right now."
                    } else if (safeItems.isEmpty()) {
                        if (tamil) "${items.size} private / ongoing notifications இருக்கு — privacy-க்காக அதை நான் சத்தமா படிக்கல." else "You have ${items.size} private or ongoing notifications that I'm keeping private."
                    } else {
                        val summary = safeItems.joinToString("; ") {
                            val t = SecretPatterns.redact(NotificationDigest.clip(it.title, 80).orEmpty())
                            val msg = SecretPatterns.redact(NotificationDigest.clip(it.text, 80).orEmpty())
                            "${it.appName}: $t $msg".trim()
                        }
                        "Recent notifications: $summary."
                    }
                    SingleStepResult(reply = reply, toolArg = "notifications_read(count=${items.size})", toolResult = "read=${safeItems.size},total=${items.size}")
                }
            }

            ZaraIntent.WEB_SEARCH, ZaraIntent.CALENDAR_EVENT, ZaraIntent.REMINDER,
            ZaraIntent.DOWNLOAD_FILE, ZaraIntent.SCREEN_AUTOMATION, ZaraIntent.UNKNOWN, -> {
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

        // Multi-turn completion if invoked inside multi-step plan, LiveVoice, or typed overlay input
        if (BrainChat.resolve(context) != null) {
            val reply = VoiceFastBrain.reply(
                context = context,
                userText = inputToModel,
                recentTurns = history,
                contextSummary = contextSummary,
            )
            if (!reply.isNullOrBlank()) {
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

    private suspend fun resolveOrClarifyMessagingStep(
        context: Context,
        task: VoiceSubTask,
        understanding: VoiceUnderstanding,
        remainingTasks: List<VoiceSubTask>,
        tamil: Boolean,
        isWhatsApp: Boolean,
    ): SingleStepResult {
        val entities = task.entities
        val channelTag = if (isWhatsApp) "whatsapp" else "sms"
        val recipient = entities.contactName ?: entities.phoneNumber
        val body = entities.messageContent?.takeIf { it.isNotBlank() }

        if (recipient.isNullOrBlank()) {
            val q = if (isWhatsApp) {
                if (tamil) "WhatsApp-ல யாருக்கு message அனுப்பணும்?" else "Who should I message on WhatsApp?"
            } else {
                if (tamil) "யாருக்கு SMS அனுப்பணும்?" else "Who should I send the SMS to?"
            }
            return requestClarification(task, understanding, remainingTasks, q, "$channelTag(clarify_recipient)")
        }

        val resolvedPair: Pair<String, String?> = when (
            val lookup = ZaraTamilCommandEngine.resolveMessagingRecipient(context, recipient, understanding.originalTranscript)
        ) {
            is ZaraTamilCommandEngine.ContactLookupResult.ExactUnique -> lookup.displayName to lookup.number
            ZaraTamilCommandEngine.ContactLookupResult.MissingPermission -> {
                val msg = if (tamil) {
                    "Contacts access permission இல்ல, அதனால '$recipient' contact தேட முடியல. Settings-ல Contacts permission allow பண்ணுங்க."
                } else {
                    "Contacts permission is needed to find '$recipient' in your contacts."
                }
                return SingleStepResult(
                    reply = msg,
                    toolArg = "$channelTag(no_contacts_permission)",
                    toolResult = "permission_required",
                    error = "missing_contacts_permission",
                    stepReport = VerifiedStepResult(
                        actionId = "${task.intent.name}_${task.order}",
                        requestedOperation = task.rawClause,
                        selectedTool = "zara_$channelTag",
                        status = ExecutionStatus.WAITING_FOR_PERMISSION,
                        actualResult = msg,
                        verificationStatus = "contacts_permission_missing",
                        errorDetails = "missing_contacts_permission",
                        userInteractionRequired = true,
                    ),
                )
            }
            ZaraTamilCommandEngine.ContactLookupResult.NotFound -> {
                val q = if (isWhatsApp) {
                    if (tamil) "'$recipient' contact கிடைக்கல. WhatsApp-ல யாருக்கு message அனுப்பணும்னு சரியான பேரு அல்லது number சொல்லுங்க."
                    else "I couldn't find a saved contact matching '$recipient'. Who would you like to message on WhatsApp?"
                } else {
                    if (tamil) "'$recipient' contact கிடைக்கல. யாருக்கு SMS அனுப்பணும்னு சரியான பேரு அல்லது number சொல்லுங்க."
                    else "I couldn't find a saved contact matching '$recipient'. Who should I send the SMS to?"
                }
                return requestClarification(
                    task = task.copy(clarificationRequired = true),
                    understanding = understanding,
                    remainingTasks = remainingTasks,
                    question = q,
                    toolArg = "$channelTag(clarify_unknown_recipient)",
                    updatedEntities = entities.copy(contactName = null, phoneNumber = null, messageContent = body),
                )
            }
            is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous -> {
                val candidates = lookup.candidates.take(5)
                val optionLabels = ZaraTamilCommandEngine.buildDisambiguatedOptionLabels(candidates)
                val q = if (tamil) {
                    "ஒன்றுக்கும் மேற்பட்ட contacts இருக்கு. யாருக்கு message அனுப்பணும்?"
                } else {
                    "Multiple contacts matched '$recipient'. Which one should I message?"
                }
                when (val ans = AskUserBroker.shared.ask(q, optionLabels + "Cancel", timeoutMs = 45_000L)) {
                    is AskUserAnswer.Answered -> {
                        val trimmed = ZaraTamilCommandEngine.stripLeadingWakePhrase(ans.text.trim()).ifBlank { ans.text.trim() }
                        val lowerAns = trimmed.lowercase(Locale.ROOT)
                        if (lowerAns in setOf("cancel", "no", "stop", "vendam", "venam", "நிறுத்து", "வேண்டாம்")) {
                            val cancelReply = if (tamil) "சரி, message cancel பண்ணிட்டேன்." else "Okay, message cancelled."
                            return SingleStepResult(
                                reply = cancelReply,
                                toolArg = "$channelTag(cancelled)",
                                toolResult = "cancelled",
                                error = "message_cancelled",
                            )
                        }
                        val chosen = ZaraTamilCommandEngine.matchDisambiguatedCandidate(lowerAns, candidates, optionLabels)
                        if (chosen == null) {
                            val retryQ = if (tamil) {
                                "'$trimmed' புரியல. யாருக்கு message அனுப்பணும்னு சரியா சொல்லுங்க."
                            } else {
                                "I didn't match '$trimmed' to those contacts. Who would you like to message?"
                            }
                            return requestClarification(
                                task = task.copy(clarificationRequired = true),
                                understanding = understanding,
                                remainingTasks = remainingTasks,
                                question = retryQ,
                                toolArg = "$channelTag(clarify_ambiguous_retry)",
                                updatedEntities = entities.copy(contactName = null, phoneNumber = null, messageContent = body),
                            )
                        }
                        AppContactsBridge.recordDisambiguationChoice(context, recipient, chosen.first, chosen.second)
                        chosen.first to chosen.second
                    }
                    AskUserAnswer.Dismissed -> {
                        val cancelReply = if (tamil) "சரி, message cancel பண்ணிட்டேன்." else "Okay, message cancelled."
                        return SingleStepResult(reply = cancelReply, toolArg = "$channelTag(cancelled)", toolResult = "cancelled", error = "message_cancelled")
                    }
                    AskUserAnswer.Timeout -> {
                        val timeoutReply = if (tamil) "நேரம் முடிஞ்சது, message cancel பண்ணிட்டேன்." else "Timed out waiting for contact selection."
                        return SingleStepResult(reply = timeoutReply, toolArg = "$channelTag(timeout)", toolResult = "timeout", error = "message_timeout")
                    }
                    AskUserAnswer.Busy -> {
                        val listText = optionLabels.mapIndexed { idx, label -> "${idx + 1}. $label" }.joinToString(", ")
                        val busyQ = if (tamil) {
                            "பல contacts இருக்கு: $listText. யாருக்கு message அனுப்பணும்?"
                        } else {
                            "Multiple contacts matched '$recipient': $listText. Who should I message?"
                        }
                        return requestClarification(
                            task = task.copy(clarificationRequired = true),
                            understanding = understanding,
                            remainingTasks = remainingTasks,
                            question = busyQ,
                            toolArg = "$channelTag(clarify_ambiguous_recipient)",
                            updatedEntities = entities.copy(contactName = null, phoneNumber = null, messageContent = body),
                        )
                    }
                }
            }
        }

        val (resolvedName, resolvedNumber) = resolvedPair
        if (task.clarificationRequired || body.isNullOrBlank()) {
            val q = if (isWhatsApp) {
                if (tamil) "WhatsApp-ல $resolvedName-க்கு என்ன message அனுப்பணும்?" else "What message should I send to $resolvedName on WhatsApp?"
            } else {
                if (tamil) "$resolvedName-க்கு என்ன SMS message அனுப்பணும்?" else "What SMS message should I send to $resolvedName?"
            }
            return requestClarification(
                task = task.copy(clarificationRequired = false),
                understanding = understanding,
                remainingTasks = remainingTasks,
                question = q,
                toolArg = "$channelTag(clarify_message,recipient=$resolvedName)",
                recordedContactName = resolvedName,
                updatedEntities = entities.copy(contactName = resolvedName, phoneNumber = resolvedNumber, messageContent = null),
            )
        }

        return if (isWhatsApp) {
            val res = ZaraTamilCommandEngine.sendWhatsAppVerified(
                context = context,
                recipient = resolvedName,
                message = body,
                tamil = tamil,
                resolvedPhoneOverride = resolvedNumber,
            )
            SingleStepResult(
                reply = res.replyText,
                toolArg = "whatsapp(recipient=$resolvedName,message=<${body.length}c>)",
                toolResult = "${res.status.name}:${res.verificationEvidence}",
                error = res.errorCode,
                recordedContactName = resolvedName,
                recordedOpenedApp = res.openedApp,
                stepReport = VerifiedStepResult(
                    actionId = "${task.intent.name}_${task.order}",
                    requestedOperation = task.rawClause,
                    selectedTool = "zara_whatsapp_send",
                    status = res.status,
                    actualResult = res.replyText,
                    verificationStatus = res.verificationEvidence.ifBlank { res.status.name },
                    errorDetails = res.errorCode,
                    userInteractionRequired = res.status == ExecutionStatus.PREFILLED,
                ),
            )
        } else {
            dispatchSmsPreFill(context, resolvedName, body, tamil, resolvedPhoneOverride = resolvedNumber)
        }
    }

    private fun requestClarification(
        task: VoiceSubTask,
        understanding: VoiceUnderstanding,
        remainingTasks: List<VoiceSubTask>,
        question: String,
        toolArg: String,
        recordedContactName: String? = null,
        updatedEntities: ExtractedEntities = task.entities,
        originalUtteranceOverride: String? = null,
    ): SingleStepResult {
        VoiceSessionContext.shared.setPendingClarification(
            task = task.copy(entities = updatedEntities),
            originalUtterance = originalUtteranceOverride ?: understanding.originalTranscript,
            question = question,
            remainingTasks = remainingTasks,
        )
        return SingleStepResult(
            reply = question,
            toolArg = toolArg,
            toolResult = "clarification_requested",
            pausedForClarification = true,
            recordedContactName = recordedContactName,
            stepReport = VerifiedStepResult(
                actionId = "${task.intent.name}_${task.order}",
                requestedOperation = task.rawClause,
                selectedTool = "clarification_prompt",
                status = ExecutionStatus.WAITING_FOR_USER,
                actualResult = question,
                verificationStatus = "waiting_for_user_clarification",
                userInteractionRequired = true,
            ),
        )
    }

    private suspend fun resolvePendingClarificationTurn(
        context: Context,
        pending: VoiceSessionContext.PendingClarification,
        remainingTasks: List<VoiceSubTask>,
        userReply: String,
        understanding: VoiceUnderstanding,
        isActiveConversation: Boolean,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)?,
    ): ExecutionOutcome {
        val cleanReply = ZaraTamilCommandEngine.stripLeadingWakePhrase(userReply).ifBlank { userReply }.trim()
        VoiceSessionContext.shared.recordUserTurn(cleanReply, pending.task.intent.name)
        val snapshot = VoiceSessionContext.shared.snapshot()

        val pTask = pending.task
        val mergedTask: VoiceSubTask? = if (pTask.entities.otherEntities["deferred_ui_continuation"] == "true") {
            pTask.copy(
                clarificationRequired = false,
                entities = pTask.entities.copy(
                    otherEntities = pTask.entities.otherEntities - "deferred_ui_continuation",
                ),
            )
        } else {
            when (pTask.intent) {
            ZaraIntent.WHATSAPP_MESSAGE, ZaraIntent.SMS_MESSAGE -> {
                val recipient = pTask.entities.contactName ?: pTask.entities.phoneNumber
                if (recipient.isNullOrBlank()) {
                    val subEnt = understanding.subTasks.firstOrNull {
                        it.intent == ZaraIntent.WHATSAPP_MESSAGE || it.intent == ZaraIntent.SMS_MESSAGE
                    }?.entities
                    val digits = subEnt?.phoneNumber ?: ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(cleanReply)
                    val cleanRec = subEnt?.contactName
                        ?: VoiceIntelligenceEngine.extractCleanContactEntity(cleanReply)
                        ?: cleanReply
                    val mergedBody = pTask.entities.messageContent?.takeIf { it.isNotBlank() }
                        ?: subEnt?.messageContent?.takeIf { it.isNotBlank() }
                    pTask.copy(
                        clarificationRequired = false,
                        entities = pTask.entities.copy(
                            contactName = if (digits == null) cleanRec else null,
                            phoneNumber = digits,
                            messageContent = mergedBody,
                        ),
                    )
                } else {
                    val cleanedBody = stripTrailingQuoteParticle(cleanReply).ifBlank { cleanReply }
                    pTask.copy(
                        clarificationRequired = false,
                        entities = pTask.entities.copy(messageContent = cleanedBody),
                    )
                }
            }

            ZaraIntent.SET_ALARM -> {
                val alarmParse = VoiceIntelligenceEngine.analyze("set alarm $cleanReply")
                val parsed = alarmParse.subTasks.firstOrNull { it.intent == ZaraIntent.SET_ALARM }?.entities
                if (parsed?.alarmHour == null) {
                    val directTry = ZaraTamilCommandEngine.trySetAlarmFromUtterance(
                        context = context,
                        lower = cleanReply.lowercase(Locale.ROOT),
                        tamil = tamil,
                        requireKeyword = false,
                    )
                    if (directTry != null) {
                        return if (remainingTasks.isNotEmpty()) {
                            runOrderedTasks(
                                context = context,
                                orderedTasks = remainingTasks,
                                understanding = understanding,
                                snapshot = snapshot,
                                tamil = tamil,
                                isActiveConversation = isActiveConversation,
                                initialReplies = listOf(directTry),
                                initialToolArgs = listOf("set_alarm_clarified"),
                                onBeforeCall = onBeforeCall,
                                onStreamSentence = onStreamSentence,
                            )
                        } else {
                            VoiceSessionContext.shared.recordAssistantTurn(text = directTry, actionSummary = "clarification_resolved:SET_ALARM")
                            ExecutionOutcome(
                                handled = true,
                                replyText = directTry,
                                summaryTitle = "Set alarm",
                                providerModel = "native_clarification",
                                toolArguments = listOf("set_alarm_clarified"),
                                toolResultSummary = directTry,
                            )
                        }
                    }
                    val retryQ = if (tamil) "சரியான நேரம் சொல்லுங்க, alarm set பண்றேன்." else "Please specify a valid time for the alarm."
                    VoiceSessionContext.shared.setPendingClarification(pTask, pending.originalUtterance, retryQ, remainingTasks)
                    VoiceSessionContext.shared.recordAssistantTurn(text = retryQ, actionSummary = "clarify_alarm_retry")
                    return ExecutionOutcome(
                        handled = true,
                        replyText = retryQ,
                        summaryTitle = "Set alarm",
                        providerModel = "native_clarification",
                        toolArguments = listOf("set_alarm_retry"),
                        toolResultSummary = retryQ,
                    )
                }
                pTask.copy(
                    clarificationRequired = false,
                    entities = pTask.entities.copy(
                        alarmHour = parsed.alarmHour,
                        alarmMinute = parsed.alarmMinute ?: 0,
                        time = parsed.time,
                        date = parsed.date ?: pTask.entities.date,
                    ),
                )
            }

            ZaraIntent.PHONE_CALL -> {
                val phone = ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(cleanReply)
                val contact = if (phone == null) {
                    VoiceIntelligenceEngine.extractCleanContactEntity(cleanReply) ?: cleanReply
                } else null
                pTask.copy(
                    rawClause = cleanReply,
                    clarificationRequired = false,
                    entities = pTask.entities.copy(contactName = contact, phoneNumber = phone),
                )
            }

            ZaraIntent.CONTACT_LOOKUP -> pTask.copy(
                rawClause = cleanReply,
                clarificationRequired = false,
                entities = pTask.entities.copy(
                    contactName = VoiceIntelligenceEngine.extractCleanContactEntity(cleanReply) ?: cleanReply,
                ),
            )

            ZaraIntent.OPEN_APPLICATION -> {
                val parsedApp = VoiceIntelligenceEngine.analyze("open $cleanReply")
                    .subTasks
                    .firstOrNull { it.intent == ZaraIntent.OPEN_APPLICATION }
                    ?.entities
                    ?.targetApplication
                pTask.copy(
                    rawClause = cleanReply,
                    clarificationRequired = false,
                    entities = pTask.entities.copy(targetApplication = parsedApp?.takeIf { it.isNotBlank() } ?: cleanReply),
                )
            }

            ZaraIntent.SET_TIMER -> {
                val timerParse = VoiceIntelligenceEngine.analyze("set timer $cleanReply")
                val secs = timerParse.subTasks.firstOrNull { it.intent == ZaraIntent.SET_TIMER }?.entities?.durationSeconds
                if (secs == null || secs <= 0) {
                    val retryQ = if (tamil) "எத்தனை நிமிஷம் அல்லது செகண்ட் timer வைக்கணும்?" else "How many minutes or seconds should I set the timer for?"
                    VoiceSessionContext.shared.setPendingClarification(pTask, pending.originalUtterance, retryQ, remainingTasks)
                    VoiceSessionContext.shared.recordAssistantTurn(text = retryQ, actionSummary = "clarify_timer_retry")
                    return ExecutionOutcome(
                        handled = true,
                        replyText = retryQ,
                        summaryTitle = "Set timer",
                        providerModel = "native_clarification",
                        toolArguments = listOf("set_timer_retry"),
                        toolResultSummary = retryQ,
                    )
                }
                pTask.copy(clarificationRequired = false, entities = pTask.entities.copy(durationSeconds = secs))
            }

            ZaraIntent.NAVIGATION -> {
                val parsedLoc = VoiceIntelligenceEngine.analyze("navigate to $cleanReply")
                    .subTasks
                    .firstOrNull { it.intent == ZaraIntent.NAVIGATION }
                    ?.entities
                    ?.location
                pTask.copy(
                    rawClause = cleanReply,
                    clarificationRequired = false,
                    entities = pTask.entities.copy(location = parsedLoc?.takeIf { it.isNotBlank() } ?: cleanReply),
                )
            }

            ZaraIntent.YOUTUBE_SEARCH, ZaraIntent.YOUTUBE_PLAY, ZaraIntent.MUSIC_PLAYBACK,
            ZaraIntent.VIDEO_PLAY, ZaraIntent.VIDEO_CONTINUE, -> {
                val cleanQ = VoiceIntelligenceEngine.extractSearchOrMediaQuery(cleanReply, preserveSongsPlural = true) ?: cleanReply
                pTask.copy(
                    rawClause = cleanReply,
                    clarificationRequired = false,
                    entities = pTask.entities.copy(
                        searchQuery = cleanQ,
                        songTitle = if (pTask.intent != ZaraIntent.YOUTUBE_SEARCH) cleanQ else null,
                        otherEntities = pTask.entities.otherEntities - "video_ref",
                    ),
                )
            }

            else -> null
        }
        }

        if (mergedTask == null) {
            // Never dump unknown clarifications blindly to YouTube — run normal NLU/Agent pipeline cleanly.
            val fallbackTasks = understanding.subTasks.ifEmpty { listOf(pTask.copy(rawClause = cleanReply)) }
            return runOrderedTasks(
                context = context,
                orderedTasks = fallbackTasks,
                understanding = understanding.copy(originalTranscript = pending.originalUtterance),
                snapshot = snapshot,
                tamil = tamil,
                isActiveConversation = isActiveConversation,
                onBeforeCall = onBeforeCall,
                onStreamSentence = onStreamSentence,
            )
        }

        return runOrderedTasks(
            context = context,
            orderedTasks = listOf(mergedTask) + remainingTasks,
            understanding = understanding.copy(originalTranscript = pending.originalUtterance),
            snapshot = snapshot,
            tamil = tamil,
            isActiveConversation = isActiveConversation,
            initialProviderModel = "native_clarification",
            onBeforeCall = onBeforeCall,
            onStreamSentence = if (remainingTasks.isEmpty()) onStreamSentence else null,
        )
    }

    private suspend fun dispatchSmsPreFill(
        context: Context,
        recipient: String,
        body: String,
        tamil: Boolean,
        resolvedPhoneOverride: String? = null,
    ): SingleStepResult {
        val number = resolvedPhoneOverride?.takeIf { it.isNotBlank() }
            ?: ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(recipient)
            ?: when (val lookup = ZaraTamilCommandEngine.resolveContactLookup(context, recipient)) {
                is ZaraTamilCommandEngine.ContactLookupResult.ExactUnique -> lookup.number
                is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous -> {
                    val names = lookup.candidates.take(4).joinToString(", ") { it.first }
                    val msg = if (tamil) "பல contacts இருக்கு ($names). யாருக்கு SMS அனுப்பணும்?" else "Multiple contacts matched '$recipient': $names."
                    return SingleStepResult(
                        reply = msg,
                        toolArg = "sms(recipient=$recipient)",
                        toolResult = "ambiguous",
                        error = "sms_recipient_ambiguous",
                        recordedContactName = recipient,
                        stepReport = VerifiedStepResult(
                            actionId = "SMS_MESSAGE",
                            requestedOperation = "sms($recipient)",
                            selectedTool = "zara_sms",
                            status = ExecutionStatus.WAITING_FOR_USER,
                            actualResult = msg,
                            verificationStatus = "sms_recipient_ambiguous",
                            errorDetails = "sms_recipient_ambiguous",
                            userInteractionRequired = true,
                        ),
                    )
                }
                ZaraTamilCommandEngine.ContactLookupResult.MissingPermission -> {
                    val msg = if (tamil) "Contacts permission இல்ல, அதனால $recipient number எடுக்க முடியல." else "Contacts permission is needed to find $recipient's phone number."
                    return SingleStepResult(
                        reply = msg,
                        toolArg = "sms(recipient=$recipient)",
                        toolResult = "permission_required",
                        error = "missing_contacts_permission",
                        recordedContactName = recipient,
                        stepReport = VerifiedStepResult(
                            actionId = "SMS_MESSAGE",
                            requestedOperation = "sms($recipient)",
                            selectedTool = "zara_sms",
                            status = ExecutionStatus.WAITING_FOR_PERMISSION,
                            actualResult = msg,
                            verificationStatus = "contacts_permission_missing",
                            errorDetails = "missing_contacts_permission",
                            userInteractionRequired = true,
                        ),
                    )
                }
                ZaraTamilCommandEngine.ContactLookupResult.NotFound -> null
            }
        if (number.isNullOrBlank()) {
            val errReply = if (tamil) "'$recipient' contact number கிடைக்கல, சரியான பேரு அல்லது number சொல்லுங்க." else "I couldn't find a saved number for '$recipient'."
            return SingleStepResult(
                reply = errReply,
                toolArg = "sms(recipient=$recipient)",
                toolResult = "contact_not_found",
                error = "sms_recipient_not_found",
                recordedContactName = recipient,
                stepReport = VerifiedStepResult(
                    actionId = "SMS_MESSAGE",
                    requestedOperation = "sms($recipient)",
                    selectedTool = "zara_sms",
                    status = ExecutionStatus.FAILED,
                    actualResult = errReply,
                    verificationStatus = "sms_recipient_not_found",
                    errorDetails = "sms_recipient_not_found",
                ),
            )
        }
        val res = ZaraTamilCommandEngine.sendSmsVerified(context, recipient, body, tamil)
        return SingleStepResult(
            reply = res.replyText,
            toolArg = "sms(recipient=$recipient,message=<${body.length}c>)",
            toolResult = res.verificationEvidence.ifBlank { res.replyText },
            error = res.errorCode,
            recordedContactName = res.resolvedRecipient ?: recipient,
            recordedOpenedApp = res.openedApp,
            stepReport = VerifiedStepResult(
                actionId = "SMS_MESSAGE",
                requestedOperation = "sms($recipient)",
                selectedTool = "zara_sms",
                status = res.status,
                actualResult = res.replyText,
                verificationStatus = res.verificationEvidence.ifBlank { res.status.name.lowercase(Locale.ROOT) },
                errorDetails = res.errorCode,
                userInteractionRequired = res.status == ExecutionStatus.PREFILLED || res.status == ExecutionStatus.WAITING_FOR_USER,
            ),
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
                it.intent == ZaraIntent.DOWNLOAD_FILE ||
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
        snapshot.lastVideoTitle?.let { add("Last video title: \"$it\"") }
            ?: snapshot.lastVideoQuery?.let { add("Last video query: \"$it\"") }
        snapshot.lastMediaTitle?.let { add("Last media playing: \"$it\"") }
        snapshot.lastSearchQuery?.let { add("Last search query: \"$it\"") }
        snapshot.lastContactName?.let { add("Last contact: \"$it\"") }
        snapshot.lastOpenedApp?.let { add("Last opened app: \"$it\"") }
        snapshot.lastActionSummary?.let { add("Last action: $it") }
    }.joinToString(" | ")

    internal fun buildContextAugmentedUserInput(
        clause: String,
        understanding: VoiceUnderstanding,
        snapshot: VoiceSessionContext.ContextSnapshot,
    ): String {
        val summary = buildContextSummaryForPrompt(snapshot)
        if (summary.isBlank()) return clause
        val lower = clause.lowercase(Locale.ROOT)
        val isShortOrAnaphoric = lower.split(Regex("\\s+")).size <= 7 ||
            VoiceIntelligenceEngine.containsMediaPronoun(clause) ||
            ZaraLanguagePolicy.isExplanationRequest(clause) ||
            listOf("why", "how", "what about", "explain", "simpler", "first", "second", "previous", "last", "same", "yen", "epdi", "athu", "ithu", "munnadi")
                .any { lower.contains(it) }
        return if (snapshot.recentTurns.isEmpty() || isShortOrAnaphoric) {
            "$clause [Active context: $summary]"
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
        return if (summary.isNotBlank()) "$base\n\n[Active voice session context: $summary]" else base
    }

    private fun videoResultToStepResult(
        toolArg: String,
        result: ZaraVideoPlaybackEngine.PlaybackResult,
        fallbackOpenedApp: String,
        markProducedSong: Boolean,
        failErrorCode: String,
    ): SingleStepResult {
        val isFailed = result.status == ZaraVideoPlaybackEngine.PlaybackStatus.FAILED
        val isPlaying = result.status == ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING
        val isOpened = result.status == ZaraVideoPlaybackEngine.PlaybackStatus.OPENED
        val verifiedTitle = result.videoTitle?.takeIf { it.isNotBlank() }
        val openedApp = if (!isFailed) (result.targetPackage ?: fallbackOpenedApp) else null
        val stepStatus = when (result.status) {
            ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING,
            ZaraVideoPlaybackEngine.PlaybackStatus.PAUSED -> ExecutionStatus.VERIFIED
            ZaraVideoPlaybackEngine.PlaybackStatus.SELECTED,
            ZaraVideoPlaybackEngine.PlaybackStatus.OPENED,
            ZaraVideoPlaybackEngine.PlaybackStatus.SEARCHED,
            ZaraVideoPlaybackEngine.PlaybackStatus.SEARCH_ONLY -> ExecutionStatus.OPENED
            ZaraVideoPlaybackEngine.PlaybackStatus.FAILED -> ExecutionStatus.FAILED
        }
        return SingleStepResult(
            reply = result.replyText,
            toolArg = toolArg,
            toolResult = "status=${result.status.name};${result.verificationEvidence}",
            error = if (isFailed) failErrorCode else null,
            recordedSearchQuery = result.query,
            recordedVideoQuery = result.query,
            recordedVideoTitle = if (isPlaying) (verifiedTitle ?: result.query) else verifiedTitle,
            recordedVideoUrl = result.targetUrl,
            recordedOpenedApp = openedApp,
            producedSongTitle = if (markProducedSong && !isFailed) (verifiedTitle ?: result.query) else null,
            recordedMediaTitle = if (isPlaying) (verifiedTitle ?: result.query) else null,
            recordedMediaApp = if (isPlaying) openedApp else null,
            stepReport = VerifiedStepResult(
                actionId = "MEDIA_${result.status.name}",
                requestedOperation = result.query ?: toolArg,
                selectedTool = fallbackOpenedApp.lowercase(Locale.ROOT),
                status = stepStatus,
                actualResult = result.replyText,
                verificationStatus = result.verificationEvidence,
                errorDetails = if (isFailed) failErrorCode else null,
                userInteractionRequired = result.status == ZaraVideoPlaybackEngine.PlaybackStatus.SEARCH_ONLY && !isOpened,
            ),
        )
    }

    private fun resolveActiveBrainLabel(context: Context): String = runCatching {
        val b = BrainChat.resolve(context)
        if (b != null) "${b.endpoint.id}/${b.modelId}" else "no_brain_configured"
    }.getOrDefault("unknown")

    private val OFFLINE_SUPPORTED_INTENTS = setOf(
        ZaraIntent.FLASHLIGHT_CONTROL,
        ZaraIntent.VOLUME_CONTROL,
        ZaraIntent.DEVICE_STATUS,
        ZaraIntent.WIFI_CONTROL,
        ZaraIntent.BLUETOOTH_CONTROL,
        ZaraIntent.OPEN_APPLICATION,
        ZaraIntent.DEVICE_SETTINGS,
        ZaraIntent.MEDIA_CONTROL,
        ZaraIntent.MUSIC_PLAYBACK,
        ZaraIntent.SHOW_ALARMS,
        ZaraIntent.SET_ALARM,
        ZaraIntent.SET_TIMER,
        ZaraIntent.PHONE_CALL,
        ZaraIntent.SMS_MESSAGE,
        ZaraIntent.TIME_DATE,
        ZaraIntent.GREETING_THANKS,
        ZaraIntent.CREATOR_IDENTITY,
    )

    internal fun isOfflineNoteCommand(rawText: String): Boolean {
        val lower = rawText.lowercase(Locale.ROOT)
        return listOf("note", "notes", "குறிப்பு").any { lower.contains(it) } &&
            listOf("save", "add", "remember", "find", "search", "get", "read", "show", "list", "eduthu", "kudu", "edutha", "எடு", "சேமி")
                .any { lower.contains(it) }
    }

    internal fun canExecuteOffline(rawText: String, understanding: VoiceUnderstanding): Boolean {
        if (isOfflineNoteCommand(rawText)) return true
        val tasks = understanding.subTasks
        if (tasks.isEmpty()) return false
        return tasks.all { it.intent in OFFLINE_SUPPORTED_INTENTS }
    }

    /**
     * Executes strictly deterministic local hardware, device-state, alarm, SMS, or saved-note actions
     * when offline (Feature 07). Never uses a substitute LLM or claims Gemini answered online.
     */
    suspend fun executeOfflineDeterministic(
        context: Context,
        rawText: String,
        understanding: VoiceUnderstanding,
        tamil: Boolean,
    ): ExecutionOutcome {
        if (isOfflineNoteCommand(rawText)) {
            return handleOfflineNote(context, rawText, tamil)
        }
        if (!canExecuteOffline(rawText, understanding)) {
            return ExecutionOutcome(
                handled = true,
                replyText = if (tamil) {
                    "இப்போ internet connection இல்லாததால இந்த online தகவலை Gemini மூலம் பார்க்க முடியல. Torch, volume, alarm, apps, saved notes போன்ற offline commands மட்டும் இப்போ வேலை செய்யும்."
                } else {
                    "You're offline right now, so I need internet access for Gemini to answer that. Local commands like flashlight, volume, alarms, media controls, opening apps, and saved notes still work offline."
                },
                summaryTitle = "Offline",
                providerModel = "offline_requires_internet",
                responseStatus = "offline_requires_internet",
                errors = listOf("offline_requires_internet"),
                aiInputSummary = rawText.take(140),
                executionStatus = ExecutionStatus.FAILED,
            )
        }
        val res = execute(context, understanding, isActiveConversation = false, source = "offline")
        if (res.shouldDelegateToAgentCore || !res.handled) {
            return ExecutionOutcome(
                handled = true,
                replyText = if (tamil) {
                    "Internet connection இல்லாததால இந்த செயலை இப்போ இயக்க முடியல."
                } else {
                    "You're offline right now, so that multi-step action needs internet connectivity."
                },
                summaryTitle = "Offline",
                providerModel = "offline_requires_internet",
                responseStatus = "offline_requires_internet",
                errors = listOf("offline_requires_internet"),
                aiInputSummary = rawText.take(140),
                executionStatus = ExecutionStatus.FAILED,
            )
        }
        return res.copy(
            providerModel = "offline_deterministic_local",
            responseStatus = if (res.errors.isEmpty()) "offline_ok" else res.responseStatus,
        )
    }

    private fun handleOfflineNote(context: Context, rawText: String, tamil: Boolean): ExecutionOutcome {
        val store = ZaraKnowledgeStore.get(context)
        val lower = rawText.lowercase(Locale.ROOT)
        val isSave = listOf("save", "store", "add", "remember", "சேமி").any { lower.contains(it) } &&
            !listOf("eduthu", "kudu", "find", "search", "show", "read", "எடு").any { lower.contains(it) }
        return if (isSave) {
            val cleanContent = rawText
                .replace(Regex("(?i)\\b(indha|intha|this|information|info|note[- ]?la|notes[- ]?la|save|pannu|panna|please|zara)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { rawText.trim() }
            when (val outcome = store.saveNote(title = cleanContent.take(40), content = cleanContent, category = "offline")) {
                is ZaraKnowledgeStore.SaveOutcome.Created,
                is ZaraKnowledgeStore.SaveOutcome.Updated,
                -> ExecutionOutcome(
                    handled = true,
                    replyText = if (tamil) "சரி, இதை உங்கள் offline notes-ல save பண்ணிட்டேன்." else "Saved that to your offline notes.",
                    summaryTitle = "Offline Note",
                    providerModel = "offline_deterministic_local",
                    executionStatus = ExecutionStatus.VERIFIED,
                )
                is ZaraKnowledgeStore.SaveOutcome.Duplicate -> ExecutionOutcome(
                    handled = true,
                    replyText = if (tamil) "இந்த தகவல் ஏற்கனவே saved notes-ல இருக்கு." else "That note is already saved.",
                    summaryTitle = "Offline Note",
                    providerModel = "offline_deterministic_local",
                    executionStatus = ExecutionStatus.VERIFIED,
                )
                is ZaraKnowledgeStore.SaveOutcome.Rejected -> ExecutionOutcome(
                    handled = true,
                    replyText = outcome.reason,
                    summaryTitle = "Note Blocked",
                    providerModel = "offline_deterministic_local",
                    executionStatus = ExecutionStatus.FAILED,
                )
            }
        } else {
            val cleanedQuery = rawText
                .replace(Regex("(?i)\\b(zara|naan|save|panna|notes?|eduthu|kudu|find|search|show|get|read|my|indha)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val hits = store.search(cleanedQuery, limit = 3)
            val reply = if (hits.isEmpty()) {
                if (tamil) "'$cleanedQuery' தொடர்பான saved notes எதுவும் கிடைக்கல." else "I didn't find any saved notes matching '$cleanedQuery'."
            } else {
                hits.joinToString("\n\n") { h -> "${h.title} (${h.category}): ${h.content.take(240)}" }
            }
            ExecutionOutcome(
                handled = true,
                replyText = reply,
                summaryTitle = "Offline Notes",
                providerModel = "offline_deterministic_local",
                executionStatus = if (hits.isEmpty()) ExecutionStatus.FAILED else ExecutionStatus.VERIFIED,
            )
        }
    }
}
