package com.aura.aura_ui.zara

import android.content.Context
import com.aura.aura_ui.agent.conversation.BrainChat

/**
 * Single authoritative entry point connecting:
 * 1. Input normalization (uniform wake-phrase stripping preserving raw transcript),
 * 2. Active session context retrieval ([VoiceSessionContext]),
 * 3. Deterministic + bilingual Tamil/Tanglish/English NLU ([VoiceIntelligenceEngine]),
 * 4. Complexity & tool-need route selection across verified direct execution, multi-turn
 *    clarification resume, full Koog/MCP AgentCore delegation (Gemini / BYOK brain), and
 *    graceful offline fallback when no LLM provider is configured.
 */
object ZaraUnifiedRouter {

    enum class RouteLane {
        CLARIFICATION_RESUME,
        VERIFIED_DIRECT_EXECUTOR,
        AGENT_CORE_COMPLEX,
        OFFLINE_SAFE_FALLBACK,
    }

    data class RoutingDecision(
        val originalInput: String,
        val normalizedCommand: String,
        val understanding: VoiceUnderstanding,
        val lane: RouteLane,
        val reason: String,
        val requiresToolsOrReasoning: Boolean,
    )

    private val NON_DEVICE_PURE_QA_INTENTS = setOf(
        ZaraIntent.CONVERSATION,
        ZaraIntent.QUESTION_ANSWER,
        ZaraIntent.GREETING_THANKS,
        ZaraIntent.CREATOR_IDENTITY,
        ZaraIntent.TIME_DATE,
        ZaraIntent.RECOMMEND_MUSIC,
    )

    private val AGENT_CORE_DELEGATED_INTENTS = setOf(
        ZaraIntent.SCREEN_AUTOMATION,
        ZaraIntent.CALENDAR_EVENT,
        ZaraIntent.REMINDER,
        ZaraIntent.WEB_SEARCH,
        ZaraIntent.UNKNOWN,
    )

    /** Pure-JVM routing planner usable in both production runtime and regression tests. */
    fun planTurn(
        rawInput: String,
        contextSnapshot: VoiceSessionContext.ContextSnapshot,
        tamilConfigured: Boolean,
        directCommandsEnabled: Boolean,
        hasBrainConfigured: Boolean,
    ): RoutingDecision {
        val stripped = ZaraTamilCommandEngine.stripLeadingWakePhrase(rawInput).ifBlank { rawInput.trim() }
        val understanding = VoiceIntelligenceEngine.analyze(
            originalTranscript = rawInput,
            finalTranscript = rawInput,
            contextSnapshot = contextSnapshot,
            tamilConfigured = tamilConfigured,
        )

        if (contextSnapshot.pendingClarification != null) {
            return RoutingDecision(
                originalInput = rawInput,
                normalizedCommand = stripped,
                understanding = understanding,
                lane = RouteLane.CLARIFICATION_RESUME,
                reason = "pending_clarification_active",
                requiresToolsOrReasoning = false,
            )
        }

        val hasDeviceAction = understanding.subTasks.any { it.intent !in NON_DEVICE_PURE_QA_INTENTS }
        val needsComplexAgent = understanding.subTasks.isEmpty() ||
            understanding.subTasks.any { it.intent in AGENT_CORE_DELEGATED_INTENTS } ||
            (!directCommandsEnabled && hasDeviceAction)

        if (needsComplexAgent) {
            val lane = if (hasBrainConfigured) RouteLane.AGENT_CORE_COMPLEX else RouteLane.OFFLINE_SAFE_FALLBACK
            return RoutingDecision(
                originalInput = rawInput,
                normalizedCommand = stripped,
                understanding = understanding,
                lane = lane,
                reason = if (hasBrainConfigured) "complex_or_tool_request_to_agent_core" else "complex_request_no_llm_configured",
                requiresToolsOrReasoning = true,
            )
        }

        return RoutingDecision(
            originalInput = rawInput,
            normalizedCommand = stripped,
            understanding = understanding,
            lane = RouteLane.VERIFIED_DIRECT_EXECUTOR,
            reason = if (hasDeviceAction) "verified_local_execution" else "fast_qa_with_session_context",
            requiresToolsOrReasoning = hasDeviceAction,
        )
    }

    /** Executes one routed voice or typed turn through [VoiceTaskExecutor] with consistent tracing context. */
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
        ),
        onBeforeCall: (() -> Unit)? = null,
        onStreamSentence: (suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit)? = null,
    ): VoiceTaskExecutor.ExecutionOutcome {
        return VoiceTaskExecutor.execute(
            context = context,
            understanding = decision.understanding,
            isActiveConversation = isActiveConversation,
            source = source,
            onBeforeCall = onBeforeCall,
            onStreamSentence = onStreamSentence,
        )
    }
}
