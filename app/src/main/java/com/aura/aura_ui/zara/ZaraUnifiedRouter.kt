package com.aura.aura_ui.zara

import android.content.Context
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.mcp.server.SensitivePolicy

/**
 * Single Gemini-First central gateway connecting:
 * 1. Input normalization (wake-phrase stripping + bilingual detection + privacy redaction),
 * 2. Active session context hydration ([VoiceSessionContext]),
 * 3. Deterministic NLU hint extraction ([VoiceIntelligenceEngine]) — strictly as context &
 *    parameter hints for Gemini, NEVER as a reasoning/execution bypass,
 * 4. Strict Gemini-Only route selection (`GEMINI_AGENT_GATEWAY` / `GEMINI_CONVERSATION_STREAM` /
 *    `GEMINI_UNAVAILABLE`) with honest connection/key failure reporting.
 */
object ZaraUnifiedRouter {

    enum class RouteLane {
        /** Primary Gemini AgentCore reasoning + unified tool selection gateway. */
        GEMINI_AGENT_GATEWAY,
        /** Pure conversational voice streaming directly over Gemini SSE (no tools/actions needed). */
        GEMINI_CONVERSATION_STREAM,
        /** Offline predefined deterministic device/hardware/saved-note execution (no substitute LLM). */
        OFFLINE_DETERMINISTIC_LOCAL,
        /** Device is offline and request requires internet + Gemini reasoning. */
        OFFLINE_REQUIRES_INTERNET,
        /** Gemini API key missing or Gemini unreachable: refuses offline/non-Gemini bypass cleanly. */
        GEMINI_UNAVAILABLE,
    }

    data class RoutingDecision(
        val originalInput: String,
        val normalizedCommand: String,
        val understanding: VoiceUnderstanding,
        val lane: RouteLane,
        val reason: String,
        val requiresToolsOrReasoning: Boolean,
    )

    private val NON_DEVICE_PURE_CHAT_INTENTS = setOf(
        ZaraIntent.CONVERSATION,
        ZaraIntent.GREETING_THANKS,
    )

    private val REALTIME_OR_FACT_HINTS = listOf(
        "weather", "news", "latest", "today", "price", "score", "time", "date",
        "search", "find", "who is", "who won", "recommend", "suggest", "song",
        "brightness", "battery", "storage", "notification", "alarm", "timer",
        "வானிலை", "செய்தி", "நேரம்", "தேதி", "பாட்டு", "சொல்லு",
    )

    /**
     * Pure-JVM Gemini-First planner usable in both production runtime and regression tests.
     *
     * Every user request routes through Gemini (`GEMINI_AGENT_GATEWAY` or
     * `GEMINI_CONVERSATION_STREAM`) when Gemini is configured, or fails honestly with
     * `GEMINI_UNAVAILABLE` when Gemini is unconfigured. Local regex rules never bypass Gemini.
     */
    fun planTurn(
        rawInput: String,
        contextSnapshot: VoiceSessionContext.ContextSnapshot,
        tamilConfigured: Boolean,
        directCommandsEnabled: Boolean,
        hasBrainConfigured: Boolean,
        isDeviceOnline: Boolean = true,
    ): RoutingDecision {
        val stripped = ZaraTamilCommandEngine.stripLeadingWakePhrase(rawInput).ifBlank { rawInput.trim() }
        val understanding = VoiceIntelligenceEngine.analyze(
            originalTranscript = rawInput,
            finalTranscript = rawInput,
            contextSnapshot = contextSnapshot,
            tamilConfigured = tamilConfigured,
        )

        val lower = stripped.lowercase()
        val hasDeviceAction = understanding.subTasks.any {
            it.intent !in NON_DEVICE_PURE_CHAT_INTENTS && it.intent != ZaraIntent.QUESTION_ANSWER
        }
        val mayNeedToolsOrFacts = understanding.subTasks.isEmpty() ||
            hasDeviceAction ||
            understanding.subTasks.size > 1 ||
            understanding.subTasks.any { it.intent == ZaraIntent.QUESTION_ANSWER } ||
            contextSnapshot.pendingClarification != null ||
            REALTIME_OR_FACT_HINTS.any { lower.contains(it) } ||
            VoiceIntelligenceEngine.containsMediaPronoun(stripped)

        if (!isDeviceOnline) {
            return if (VoiceTaskExecutor.canExecuteOffline(stripped, understanding)) {
                RoutingDecision(
                    originalInput = rawInput,
                    normalizedCommand = stripped,
                    understanding = understanding,
                    lane = RouteLane.OFFLINE_DETERMINISTIC_LOCAL,
                    reason = "offline_deterministic_local",
                    requiresToolsOrReasoning = false,
                )
            } else {
                RoutingDecision(
                    originalInput = rawInput,
                    normalizedCommand = stripped,
                    understanding = understanding,
                    lane = RouteLane.OFFLINE_REQUIRES_INTERNET,
                    reason = "offline_internet_required",
                    requiresToolsOrReasoning = true,
                )
            }
        }

        if (!hasBrainConfigured) {
            return RoutingDecision(
                originalInput = rawInput,
                normalizedCommand = stripped,
                understanding = understanding,
                lane = RouteLane.GEMINI_UNAVAILABLE,
                reason = "gemini_not_configured",
                requiresToolsOrReasoning = true,
            )
        }

        if (!mayNeedToolsOrFacts &&
            understanding.subTasks.size == 1 &&
            understanding.subTasks.first().intent in NON_DEVICE_PURE_CHAT_INTENTS
        ) {
            return RoutingDecision(
                originalInput = rawInput,
                normalizedCommand = stripped,
                understanding = understanding,
                lane = RouteLane.GEMINI_CONVERSATION_STREAM,
                reason = "gemini_pure_conversation_stream",
                requiresToolsOrReasoning = false,
            )
        }

        return RoutingDecision(
            originalInput = rawInput,
            normalizedCommand = stripped,
            understanding = understanding,
            lane = RouteLane.GEMINI_AGENT_GATEWAY,
            reason = if (hasDeviceAction) "gemini_gateway_device_or_tool_request" else "gemini_gateway_reasoning",
            requiresToolsOrReasoning = true,
        )
    }

    /** Screen input BEFORE it reaches Gemini: block financial app automation or redact secrets/OTPs/PINs. */
    fun screenInputBeforeGemini(rawText: String, tamil: Boolean): Pair<String, String?> {
        val policyDecision = SensitivePolicy.screenSpokenRequest(rawText)
        if (policyDecision is SensitivePolicy.Decision.Block) {
            val blockMsg = if (tamil) {
                "பாதுகாப்பு காரணத்தால் banking/payment apps அல்லது financial transactions-ஐ Zara AI இயக்காது."
            } else {
                policyDecision.message
            }
            return "" to blockMsg
        }
        val safeText = SecretPatterns.redact(rawText)
        return safeText to null
    }

    /** Build structured normalization + session context hints passed to Gemini (no bypass). */
    fun buildGeminiContextNote(
        decision: RoutingDecision,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamilConfigured: Boolean,
        contactClarificationNote: String? = null,
    ): String = buildString {
        val u = decision.understanding
        val replyMode = if (u.language == SpokenLanguage.TAMIL || u.language == SpokenLanguage.TANGLISH || u.language == SpokenLanguage.MIXED || tamilConfigured) {
            "Tamil / natural Tanglish-English mix matching user's language"
        } else {
            "Natural concise English"
        }
        appendLine("Language & tone: $replyMode.")
        appendLine("Normalized intent hints (for reference only — always reason & choose verified tools yourself): ${u.subTasks.joinToString(", ") { it.intent.name }}")
        val contract = ZaraSpeechAccuracyEngine.classifyActionContract(decision.normalizedCommand)
        appendLine(
            "Action-boundary contract: action=${contract.actionType.name}, readOnly=${contract.readOnly}, " +
                "prohibitsSubmit=${contract.prohibitsSubmit}. Strictly obey OPEN!=SEND, READ!=REPLY, TYPE!=SUBMIT, DOWNLOAD!=OPEN_BROWSER.",
        )
        if (!contactClarificationNote.isNullOrBlank()) {
            appendLine("Contact accuracy warning: $contactClarificationNote")
        }
        val hints = u.subTasks.mapNotNull { st ->
            val e = st.entities
            val parts = listOfNotNull(
                e.contactName?.let { "contact=$it" },
                e.phoneNumber?.let { "phone=$it" },
                e.targetApplication?.let { "app=$it" },
                e.songTitle?.let { "song=$it" },
                e.searchQuery?.let { "query=$it" },
                e.alarmHour?.let { h -> "time=%02d:%02d".format(h, e.alarmMinute ?: 0) },
                e.messageContent?.let { "message=$it" },
            )
            parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
        }
        if (hints.isNotEmpty()) {
            appendLine("Extracted entity hints: ${hints.joinToString(" | ")}")
        }
        snapshot.pendingClarification?.let { pc ->
            appendLine("Active pending clarification question: \"${pc.question}\" for ${pc.task.intent.name} (original: \"${pc.originalUtterance}\").")
        }
        val summary = VoiceTaskExecutor.buildContextSummaryForPrompt(snapshot)
        if (summary.isNotBlank()) {
            appendLine("Session context: $summary")
        }
    }.trim()

    /**
     * Executes one Gemini-First routed turn.
     * - [RouteLane.GEMINI_UNAVAILABLE]: fails honestly without local/Groq bypass.
     * - [RouteLane.GEMINI_CONVERSATION_STREAM]: streams directly over Gemini SSE (no offline guess).
     * - [RouteLane.GEMINI_AGENT_GATEWAY]: hands off cleanly to AgentCore Gemini tool-calling loop.
     */
    suspend fun executePlannedTurn(
        context: Context,
        rawInput: String,
        source: String,
        isActiveConversation: Boolean,
        decision: RoutingDecision = planTurn(
            rawInput = rawInput,
            contextSnapshot = VoiceSessionContext.shared.snapshot(),
            tamilConfigured = ZaraConfigStore.prefersTamil(context),
            directCommandsEnabled = ZaraConfigStore.isDirectCommandsEnabled(context),
            hasBrainConfigured = BrainChat.isConfigured(context),
            isDeviceOnline = AudioTranscriber.hasNetwork(context),
        ),
        onBeforeCall: (() -> Unit)? = null,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)? = null,
    ): VoiceTaskExecutor.ExecutionOutcome {
        val tamil = ZaraLanguagePolicy.resolveReplyMode(context, decision.normalizedCommand) ==
            ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
        val snapshot = VoiceSessionContext.shared.snapshot()

        // Privacy & SensitivePolicy pre-screen BEFORE sending any text to Gemini
        val (safeInput, policyRefusal) = screenInputBeforeGemini(decision.normalizedCommand, tamil)
        if (policyRefusal != null) {
            return VoiceTaskExecutor.ExecutionOutcome(
                handled = true,
                replyText = policyRefusal,
                summaryTitle = "Security Policy",
                providerModel = "sensitive_policy_guard",
                responseStatus = "policy_blocked",
                errors = listOf("policy_blocked"),
                aiInputSummary = "[blocked sensitive financial request]",
                executionStatus = ExecutionStatus.FAILED,
            )
        }

        // Instant Human Takeover via ZARA voice/chat command while AI Call Assistant is active
        val activeCall = com.aura.aura_ui.zara.call.ZaraCallSessionManager.session.value
        if (activeCall.aiActiveForCall &&
            !activeCall.humanTakeover &&
            com.aura.aura_ui.zara.call.ZaraCallPolicyLogic.isOwnerTakeoverPhrase(safeInput)
        ) {
            com.aura.aura_ui.zara.call.ZaraCallSessionManager.takeOverCall(context, triggerSource = "zara_voice_router")
            val msg = if (tamil) {
                "சரி, ZARA AI-ஐ நிறுத்திவிட்டேன் — இப்போது நீங்கள் நேரடியாகப் பேசலாம்."
            } else {
                "Human takeover active — ZARA AI has paused so you can speak directly on the call."
            }
            return VoiceTaskExecutor.ExecutionOutcome(
                handled = true,
                replyText = msg,
                summaryTitle = "Human Takeover",
                providerModel = "zara_call_takeover",
                responseStatus = "ok",
                aiInputSummary = safeInput.take(120),
                executionStatus = ExecutionStatus.COMPLETED,
            )
        }

        return when (decision.lane) {
            RouteLane.OFFLINE_DETERMINISTIC_LOCAL,
            RouteLane.OFFLINE_REQUIRES_INTERNET,
            -> VoiceTaskExecutor.executeOfflineDeterministic(
                context = context,
                rawText = safeInput,
                understanding = decision.understanding,
                tamil = tamil,
            )

            RouteLane.GEMINI_UNAVAILABLE -> {
                val msg = BrainChat.userFacingFailureMessage(BrainChat.FailureKind.NOT_CONFIGURED, tamil)
                VoiceTaskExecutor.ExecutionOutcome(
                    handled = true,
                    replyText = msg,
                    summaryTitle = "Gemini Setup Required",
                    providerModel = "gemini_not_configured",
                    responseStatus = "gemini_not_configured",
                    errors = listOf("gemini_not_configured"),
                    aiInputSummary = safeInput.take(140),
                    executionStatus = ExecutionStatus.FAILED,
                )
            }

            RouteLane.GEMINI_CONVERSATION_STREAM -> {
                val contextSummary = buildGeminiContextNote(decision, snapshot, tamil)
                val recentTurns = snapshot.recentTurns.map { it.role to it.text }
                val streamResult = if (onStreamSentence != null) {
                    VoiceFastBrain.streamReplyDetailed(
                        context = context,
                        userText = safeInput,
                        recentTurns = recentTurns,
                        contextSummary = contextSummary,
                        onChunk = onStreamSentence,
                    )
                } else {
                    VoiceFastBrain.replyDetailed(
                        context = context,
                        userText = safeInput,
                        recentTurns = recentTurns,
                        contextSummary = contextSummary,
                    )
                }
                when (streamResult) {
                    is BrainChat.BrainResult.Success -> {
                        VoiceSessionContext.shared.recordUserTurn(safeInput, decision.understanding.intent.name)
                        VoiceSessionContext.shared.recordAssistantTurn(
                            text = streamResult.text,
                            recommendedSong = VoiceSessionContext.extractRecommendedSongTitle(streamResult.text),
                            actionSummary = "gemini_conversation",
                        )
                        VoiceTaskExecutor.ExecutionOutcome(
                            handled = true,
                            replyText = streamResult.text,
                            summaryTitle = "Zara AI",
                            streamedViaTts = onStreamSentence != null,
                            providerModel = "gemini/${streamResult.modelId}",
                            toolResultSummary = "gemini_conversation_ok",
                            responseStatus = "ok",
                            aiInputSummary = safeInput.take(140),
                            executionStatus = ExecutionStatus.COMPLETED,
                        )
                    }
                    is BrainChat.BrainResult.Failure -> {
                        val errMsg = BrainChat.userFacingFailureMessage(streamResult.kind, tamil)
                        VoiceTaskExecutor.ExecutionOutcome(
                            handled = true,
                            replyText = errMsg,
                            summaryTitle = "Gemini Error",
                            providerModel = "gemini_error",
                            responseStatus = streamResult.kind.name.lowercase(),
                            errors = listOf(streamResult.kind.name.lowercase()),
                            aiInputSummary = safeInput.take(140),
                            executionStatus = ExecutionStatus.FAILED,
                        )
                    }
                }
            }

            RouteLane.GEMINI_AGENT_GATEWAY -> {
                val spokenContacts = decision.understanding.subTasks
                    .mapNotNull { it.entities.contactName?.trim()?.takeIf { n -> n.isNotBlank() } }
                val contactNote = if (spokenContacts.isNotEmpty()) {
                    val savedPairs = AudioTranscriber.safeContactNameHints(context).map { it to "" }
                    spokenContacts.mapNotNull { spoken ->
                        when (val out = ZaraSpeechAccuracyEngine.checkContactAmbiguity(spoken, savedPairs, tamil)) {
                            is ContactClarificationOutcome.ConfusableNeedsClarification ->
                                "Spoken '$spoken' has close contact candidate(s): ${out.candidates.joinToString(", ") { it.first }}. Ask concise clarification ('${out.clarificationQuestion}') via ask_user before calling/messaging the wrong contact."
                            else -> null
                        }
                    }.joinToString(" | ").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val contextNote = buildGeminiContextNote(decision, snapshot, tamil, contactClarificationNote = contactNote)
                VoiceSessionContext.shared.recordUserTurn(safeInput, decision.understanding.intent.name)
                VoiceTaskExecutor.ExecutionOutcome(
                    handled = false,
                    shouldDelegateToAgentCore = true,
                    agentPromptOverride = safeInput.ifBlank { decision.normalizedCommand },
                    agentContextNote = contextNote,
                    providerModel = BrainChat.resolve(context)?.let { "${it.endpoint.id}/${it.modelId}" } ?: "gemini",
                    aiInputSummary = safeInput.take(140),
                )
            }
        }
    }
}
