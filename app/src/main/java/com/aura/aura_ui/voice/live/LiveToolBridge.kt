package com.aura.aura_ui.voice.live

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import android.content.Context
import com.aura.aura_ui.agent.AgentStreamEvent
import com.aura.aura_ui.agentcore.AgentCore
import com.aura.aura_ui.agentcore.AgentEvent
import com.aura.aura_ui.agentcore.RunMode
import com.aura.aura_ui.agentcore.ToolOutcome
import com.aura.aura_ui.agentcore.TurnState
import com.aura.aura_ui.mcp.bridge.AppDeviceBridge
import com.aura.aura_ui.zara.VoiceSessionContext
import com.aura.aura_ui.zara.ZaraSpeechAccuracyEngine
import com.aura.aura_ui.zara.ZaraTamilCommandEngine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Unifies Gemini Live WebSocket function calling with ZARA's real `AgentCore` + `ToolHub` +
 * `SafetyGate` + `AskUserBroker` pipeline.
 *
 * Contract:
 * - Exposes ZARA's native device/WhatsApp/SMS/call/YouTube/download/knowledge tools PLUS key
 *   web/memory tools AND a high-level `delegate_phone_task` tool for multi-step UI automation.
 * - Every direct tool call flows through `ToolHub.runLiveStep(turn, name, args)`, enforcing
 *   `SafetyGate`, `SensitivePolicy`, `SecretPatterns`, `AskUserBroker`, and `ZaraActionContract`.
 * - Never fabricates success or bypasses owner confirmation boundaries.
 */
class LiveToolBridge(private val app: Context) {

    data class LiveExecutionResult(
        val ok: Boolean,
        val outputText: String,
        val payloadJson: JsonObject,
    )

    companion object {
        const val DELEGATE_PHONE_TASK = "delegate_phone_task"

        private val CURATED_TOOL_NAMES = setOf(
            // Device & media control
            "zara_flashlight",
            "zara_volume",
            "zara_brightness",
            "zara_device_status",
            "zara_wifi",
            "zara_bluetooth",
            "zara_set_alarm",
            "zara_set_timer",
            "zara_open_app",
            "zara_open_settings",
            "zara_youtube_play",
            "zara_media_control",
            // Communication & contacts
            "zara_find_contacts",
            "zara_whatsapp_open",
            "zara_whatsapp_send",
            "zara_sms",
            "zara_call_contact",
            "zara_notifications_summary",
            // Knowledge & notes
            "zara_note_save",
            "zara_note_update",
            "zara_note_delete",
            "zara_knowledge_search",
            // Universal Download Engine
            "search_download_sources",
            "inspect_download_link",
            "start_file_download",
            "list_downloads",
            "retry_download",
            // AgentCore memory / web / HITL tools
            "web_search",
            "web_extract",
            "memory_search",
            "memory_save",
            "propose_action",
            "ask_user",
        )

        private val NON_BLOCKING_TOOLS = setOf(
            "zara_device_status",
            "zara_find_contacts",
            "zara_notifications_summary",
            "zara_knowledge_search",
            "search_download_sources",
            "inspect_download_link",
            "list_downloads",
            "web_search",
            "web_extract",
            "memory_search",
        )

        private val delegateDescriptor = ToolDescriptor(
            name = DELEGATE_PHONE_TASK,
            description = "Run a multi-step phone screen or app automation task that requires Accessibility UI interaction (e.g. searching/browsing inside another app, reading screen elements, or navigating complex menus).",
            requiredParameters = listOf(
                ToolParameterDescriptor(
                    "goal",
                    "Clear description of the phone task or screen goal in English/Tanglish",
                    ToolParameterType.String,
                ),
            ),
            optionalParameters = emptyList(),
        )
    }

    suspend fun declarations(): List<LiveWire.LiveToolDeclaration> {
        val core = AgentCore.get(app)
        val curatedSpecs = core.liveToolSpecs()
            .filter { it.name in CURATED_TOOL_NAMES }
            .ifEmpty { ZaraTamilCommandEngine.zaraTools(app).map { it.spec } }
            .map { spec ->
                LiveWire.LiveToolDeclaration(
                    descriptor = spec.descriptor,
                    nonBlocking = spec.name in NON_BLOCKING_TOOLS,
                )
            }
        return curatedSpecs + LiveWire.LiveToolDeclaration(
            descriptor = delegateDescriptor,
            nonBlocking = false,
        )
    }

    suspend fun execute(
        name: String,
        args: JsonObject,
        lastUserUtterance: String,
        threadId: String,
        onStreamEvent: (AgentStreamEvent) -> Unit = {},
    ): LiveExecutionResult {
        val core = AgentCore.get(app)
        val cleanName = name.trim()
        val contract = ZaraSpeechAccuracyEngine.classifyActionContract(lastUserUtterance)

        if (cleanName == DELEGATE_PHONE_TASK) {
            val goal = args["goal"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (goal.isBlank()) {
                return failResult(cleanName, "goal is required.")
            }
            return runCatching {
                val reply = core.runTaskWithContext(
                    text = goal,
                    remember = true,
                    contextNote = recentContextSummary(),
                    onEvent = onStreamEvent,
                )
                val ok = !reply.startsWith("I couldn't finish", ignoreCase = true) &&
                    !reply.contains("cancelled", ignoreCase = true)
                okResult(cleanName, reply, ok = ok)
            }.getOrElse { t ->
                if (t is kotlinx.coroutines.CancellationException) throw t
                failResult(cleanName, t.message ?: "Phone task failed.")
            }
        }

        val outcome: ToolOutcome = try {
            val turn = TurnState(
                threadId = threadId,
                mode = RunMode.FOREGROUND,
                sink = { event ->
                    when (event) {
                        is AgentEvent.ToolStarted -> onStreamEvent(AgentStreamEvent.ToolStarting(event.tool, event.argsPreview))
                        is AgentEvent.ToolFinished -> onStreamEvent(
                            if (event.ok) AgentStreamEvent.ToolCompleted(event.tool, event.resultPreview)
                            else AgentStreamEvent.ToolFailed(event.tool, event.resultPreview),
                        )
                        is AgentEvent.PlanUpdated -> onStreamEvent(AgentStreamEvent.Plan(event.steps, event.done))
                        else -> Unit
                    }
                },
            ).apply {
                request = lastUserUtterance
                actionContract = contract
            }
            core.runLiveToolCall(turn, cleanName, args)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ToolOutcome("${cleanName} failed: ${t.message ?: t.javaClass.simpleName}", isError = true)
        }

        return okResult(cleanName, outcome.text, ok = !outcome.isError)
    }

    fun recentContextSummary(maxTurns: Int = 6): String? {
        val snap = VoiceSessionContext.shared.snapshot()
        val recent = snap.recentTurns.takeLast(maxTurns)
        if (recent.isEmpty()) return null
        return recent.joinToString("\n") { t -> "${t.role}: ${t.text}" }
    }

    fun deviceSnapshotSummary(): String? = runCatching {
        val fg = AppDeviceBridge(app).foregroundPackage()?.takeIf { it != app.packageName }
        fg?.let { "Foreground app package: $it" }
    }.getOrNull()

    private fun okResult(name: String, text: String, ok: Boolean): LiveExecutionResult =
        LiveExecutionResult(
            ok = ok,
            outputText = text,
            payloadJson = buildJsonObject {
                put("ok", ok)
                put("tool", name)
                put("result", text)
            },
        )

    private fun failResult(name: String, reason: String): LiveExecutionResult =
        okResult(name, reason, ok = false)
}
