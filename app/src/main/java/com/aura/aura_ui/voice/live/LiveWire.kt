package com.aura.aura_ui.voice.live

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * Wire format for the Gemini Live WebSocket API (`BidiGenerateContent` v1beta).
 *
 * Implements full bidirectional audio streaming (`16 kHz` PCM in -> `24 kHz` PCM out),
 * `inputAudioTranscription` & `outputAudioTranscription`, `tools` function declarations,
 * `toolCall` / `toolCallCancellation` / `toolResponse` round-trips, `sessionResumption`,
 * `contextWindowCompression`, `thinkingConfig` (when supported by the selected model),
 * `interactionStatus`, and structured `error` frame classification.
 */
object LiveWire {

    const val DEFAULT_MODEL = "models/gemini-3.8-live"
    const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val PCM_INPUT_MIME = "audio/pcm;rate=16000"
    const val PCM_OUTPUT_HZ = 24_000
    const val PCM_INPUT_HZ = 16_000
    const val NON_BLOCKING = "NON_BLOCKING"
    const val SCHEDULING_WHEN_IDLE = "WHEN_IDLE"
    const val SCHEDULING_INTERRUPT = "INTERRUPT"
    const val SCHEDULING_SILENT = "SILENT"

    private const val UNKNOWN_KEEP = 200
    private val json = Json { ignoreUnknownKeys = true }

    data class LiveToolDeclaration(
        val descriptor: ToolDescriptor,
        val nonBlocking: Boolean = false,
    )

    data class LiveFunctionCall(
        val id: String,
        val name: String,
        val args: JsonObject,
    )

    data class LiveFunctionResponse(
        val id: String,
        val name: String,
        val response: JsonObject,
        val scheduling: String? = null,
    )

    data class Setup(
        val voice: String,
        val vocabulary: List<String> = emptyList(),
        val resumeHandle: String? = null,
        val full: Boolean = true,
        val model: String = DEFAULT_MODEL,
        val systemInstruction: String? = null,
        val tools: List<LiveToolDeclaration> = emptyList(),
        val thinkingLevel: String? = null,
        val enableContextCompression: Boolean = true,
        val supportsNonBlockingTools: Boolean = false,
    )

    fun setup(s: Setup): String {
        val modelId = s.model.trim().let { if (it.startsWith("models/")) it else "models/$it" }
        val instruction = s.systemInstruction ?: LiveSystemPrompt.build(
            vocabulary = if (s.full) s.vocabulary else emptyList(),
        )
        return buildJsonObject {
            putJsonObject("setup") {
                put("model", modelId)
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add(JsonPrimitive("AUDIO")) }
                    putJsonObject("speechConfig") {
                        putJsonObject("voiceConfig") {
                            putJsonObject("prebuiltVoiceConfig") {
                                put("voiceName", s.voice)
                            }
                        }
                    }
                    s.thinkingLevel?.takeIf { it.isNotBlank() }?.let { lvl ->
                        putJsonObject("thinkingConfig") {
                            put("thinkingLevel", lvl)
                        }
                    }
                }
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", instruction) })
                    }
                }
                if (s.tools.isNotEmpty()) {
                    putJsonArray("tools") {
                        add(
                            buildJsonObject {
                                putJsonArray("functionDeclarations") {
                                    s.tools.forEach { decl ->
                                        add(functionDeclarationJson(decl, s.supportsNonBlockingTools))
                                    }
                                }
                            },
                        )
                    }
                }
                putJsonObject("inputAudioTranscription") {}
                putJsonObject("outputAudioTranscription") {}
                putJsonObject("realtimeInputConfig") {
                    putJsonObject("automaticActivityDetection") {
                        put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        put("endOfSpeechSensitivity", "END_SENSITIVITY_MEDIUM")
                        put("prefixPaddingMs", 160)
                        put("silenceDurationMs", 550)
                    }
                    put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                }
                if (s.enableContextCompression) {
                    putJsonObject("contextWindowCompression") {
                        putJsonObject("slidingWindow") {}
                    }
                }
                putJsonObject("sessionResumption") {
                    s.resumeHandle?.takeIf { it.isNotBlank() }?.let { put("handle", it) }
                }
            }
        }.toString()
    }

    internal fun functionDeclarationJson(
        decl: LiveToolDeclaration,
        supportsNonBlocking: Boolean,
    ): JsonObject = buildJsonObject {
        put("name", decl.descriptor.name)
        put("description", decl.descriptor.description.ifBlank { decl.descriptor.name })
        if (supportsNonBlocking && decl.nonBlocking) {
            put("behavior", NON_BLOCKING)
        }
        val required = decl.descriptor.requiredParameters
        val optional = decl.descriptor.optionalParameters
        val allParams = required + optional
        if (allParams.isNotEmpty()) {
            putJsonObject("parameters") {
                put("type", "OBJECT")
                putJsonObject("properties") {
                    allParams.forEach { param ->
                        put(param.name, parameterSchemaJson(param))
                    }
                }
                if (required.isNotEmpty()) {
                    putJsonArray("required") {
                        required.forEach { add(JsonPrimitive(it.name)) }
                    }
                }
            }
        }
    }

    private fun parameterSchemaJson(param: ToolParameterDescriptor): JsonObject = buildJsonObject {
        populateTypeFields(this, param.type)
        param.description.takeIf { it.isNotBlank() }?.let { put("description", it) }
    }

    private fun populateTypeFields(builder: kotlinx.serialization.json.JsonObjectBuilder, type: ToolParameterType) {
        when (type) {
            is ToolParameterType.String -> builder.put("type", "STRING")
            is ToolParameterType.Integer -> builder.put("type", "INTEGER")
            is ToolParameterType.Float -> builder.put("type", "NUMBER")
            is ToolParameterType.Boolean -> builder.put("type", "BOOLEAN")
            is ToolParameterType.Null -> builder.put("type", "STRING")
            is ToolParameterType.Enum -> {
                builder.put("type", "STRING")
                builder.put(
                    "enum",
                    buildJsonArray { type.entries.forEach { add(JsonPrimitive(it)) } },
                )
            }
            is ToolParameterType.List -> {
                builder.put("type", "ARRAY")
                builder.put(
                    "items",
                    buildJsonObject { populateTypeFields(this, type.itemsType) },
                )
            }
            is ToolParameterType.Object -> {
                builder.put("type", "OBJECT")
                if (type.properties.isNotEmpty()) {
                    builder.put(
                        "properties",
                        buildJsonObject {
                            type.properties.forEach { nested ->
                                put(nested.name, parameterSchemaJson(nested))
                            }
                        },
                    )
                }
                if (type.requiredProperties.isNotEmpty()) {
                    builder.put(
                        "required",
                        buildJsonArray { type.requiredProperties.forEach { add(JsonPrimitive(it)) } },
                    )
                }
            }
            else -> builder.put("type", "STRING")
        }
    }

    fun audio(base64Pcm: String): String = buildJsonObject {
        putJsonObject("realtimeInput") {
            putJsonObject("audio") {
                put("mimeType", PCM_INPUT_MIME)
                put("data", base64Pcm)
            }
        }
    }.toString()

    fun audioStreamEnd(): String = buildJsonObject {
        putJsonObject("realtimeInput") {
            put("audioStreamEnd", true)
        }
    }.toString()

    /**
     * Send an explicit conversational user turn (typed follow-up, initial wake-command, or
     * prompt injection) over `clientContent`.
     */
    fun textTurn(text: String, turnComplete: Boolean = true): String = buildJsonObject {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", text) })
                        }
                    },
                )
            }
            put("turnComplete", turnComplete)
        }
    }.toString()

    /**
     * Seed prior conversation context into a newly established Live session so voice turns
     * remember recent user/assistant exchanges from Chat UI or previous turns.
     */
    fun historySeed(turns: List<Pair<String, String>>): String? {
        val valid = turns.filter { it.second.isNotBlank() }
        if (valid.isEmpty()) return null
        return buildJsonObject {
            putJsonObject("clientContent") {
                putJsonArray("turns") {
                    valid.forEach { (role, text) ->
                        val apiRole = if (role.equals("assistant", ignoreCase = true) ||
                            role.equals("model", ignoreCase = true)
                        ) {
                            "model"
                        } else {
                            "user"
                        }
                        add(
                            buildJsonObject {
                                put("role", apiRole)
                                putJsonArray("parts") {
                                    add(buildJsonObject { put("text", text.trim()) })
                                }
                            },
                        )
                    }
                }
                put("turnComplete", false)
            }
        }.toString()
    }

    /**
     * Official `BidiGenerateContentToolResponse` sent back over the WebSocket after executing
     * local Android tools requested in `LiveEvent.ToolCalls`.
     */
    fun toolResponse(responses: List<LiveFunctionResponse>): String = buildJsonObject {
        putJsonObject("toolResponse") {
            putJsonArray("functionResponses") {
                responses.forEach { fr ->
                    add(
                        buildJsonObject {
                            put("id", fr.id)
                            put("name", fr.name)
                            put("response", fr.response)
                            fr.scheduling?.takeIf { it.isNotBlank() }?.let { put("scheduling", it) }
                        },
                    )
                }
            }
        }
    }.toString()

    fun parse(frame: String): List<LiveEvent> = runCatching {
        val root = json.parseToJsonElement(frame).jsonObject
        val out = ArrayList<LiveEvent>(4)
        root.obj("error")?.let { err ->
            out += LiveEvent.ApiError(
                code = err["code"]?.jsonPrimitive?.intOrNull ?: 0,
                status = err.str("status"),
                message = err.str("message").orEmpty(),
            )
        }
        if (root.containsKey("setupComplete")) out += LiveEvent.SetupComplete
        root.obj("serverContent")?.let { content(it, out) }
        root.obj("toolCall")?.let { tc ->
            val calls = tc.arr("functionCalls")?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = obj.str("name") ?: return@mapNotNull null
                val id = obj.str("id") ?: name
                val args = obj.obj("args") ?: JsonObject(emptyMap())
                LiveFunctionCall(id = id, name = name, args = args)
            }.orEmpty()
            if (calls.isNotEmpty()) out += LiveEvent.ToolCalls(calls)
        }
        root.obj("toolCallCancellation")?.let { cancel ->
            val ids = cancel.arr("ids")?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            if (ids.isNotEmpty()) out += LiveEvent.ToolCallCancellation(ids)
        }
        root["interactionStatus"]?.let { statusEl ->
            val statusStr = (statusEl as? JsonPrimitive)?.contentOrNull
                ?: (statusEl as? JsonObject)?.str("status")
            if (!statusStr.isNullOrBlank()) out += LiveEvent.InteractionStatus(statusStr)
        }
        root.obj("voiceActivity")?.str("voiceActivityType")?.let { type ->
            when (type) {
                "ACTIVITY_START" -> out += LiveEvent.UserActivity(started = true)
                "ACTIVITY_END" -> out += LiveEvent.UserActivity(started = false)
            }
        }
        root.obj("sessionResumptionUpdate")?.let { u ->
            out += LiveEvent.Resumption(u.str("newHandle"), u.bool("resumable") ?: false)
        }
        root.obj("goAway")?.let { out += LiveEvent.GoAway(durationMs(it.str("timeLeft"))) }
        root.obj("usageMetadata")?.let { out += LiveEvent.Usage(it["totalTokenCount"]?.jsonPrimitive?.intOrNull ?: 0) }
        if (out.isEmpty()) out += LiveEvent.Unknown(frame.take(UNKNOWN_KEEP))
        out
    }.getOrElse { listOf(LiveEvent.Unknown(frame.take(UNKNOWN_KEEP))) }

    private fun content(sc: JsonObject, out: MutableList<LiveEvent>) {
        sc.obj("modelTurn")?.arr("parts")?.forEach { part ->
            val inline = part.jsonObject.obj("inlineData")
            val b64 = inline?.str("data")
            if (!b64.isNullOrEmpty()) {
                runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.let { out += LiveEvent.Audio(it) }
            }
        }
        sc.obj("interimInputTranscription")?.str("text")?.let { out += LiveEvent.HeardPartial(it) }
        sc.obj("inputTranscription")?.let { it ->
            val t = it.str("text")
            val fin = it.bool("finished") ?: true
            if (t != null) out += LiveEvent.Heard(t, fin)
        }
        sc.obj("outputTranscription")?.let { ot ->
            val t = ot.str("text")
            val fin = ot.bool("finished") ?: false
            if (t != null) out += LiveEvent.Spoken(t, fin)
        }
        if (sc.bool("interrupted") == true) out += LiveEvent.Interrupted
        if (sc.bool("generationComplete") == true) out += LiveEvent.GenerationComplete
        if (sc.bool("turnComplete") == true) out += LiveEvent.TurnComplete
        sc["interactionStatus"]?.let { statusEl ->
            val statusStr = (statusEl as? JsonPrimitive)?.contentOrNull
                ?: (statusEl as? JsonObject)?.str("status")
            if (!statusStr.isNullOrBlank()) out += LiveEvent.InteractionStatus(statusStr)
        }
    }

    internal fun durationMs(value: String?): Long? {
        val raw = value?.trim()?.removeSuffix("s")?.takeIf { it.isNotEmpty() } ?: return null
        return raw.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String) = runCatching { this[key]?.jsonArray }.getOrNull()
    private fun JsonObject.str(key: String): String? = runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()
    private fun JsonObject.bool(key: String): Boolean? = runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()
}

sealed interface LiveEvent {
    data object SetupComplete : LiveEvent
    class Audio(val pcm24k: ByteArray) : LiveEvent
    data class HeardPartial(val text: String) : LiveEvent
    data class Heard(val text: String, val finished: Boolean = true) : LiveEvent
    data class Spoken(val text: String, val finished: Boolean = false) : LiveEvent
    data class ToolCalls(val calls: List<LiveWire.LiveFunctionCall>) : LiveEvent
    data class ToolCallCancellation(val ids: List<String>) : LiveEvent
    data class InteractionStatus(val status: String) : LiveEvent
    data class ApiError(val code: Int, val status: String?, val message: String) : LiveEvent
    data object Interrupted : LiveEvent
    data object GenerationComplete : LiveEvent
    data object TurnComplete : LiveEvent
    data class UserActivity(val started: Boolean) : LiveEvent
    data class Resumption(val handle: String?, val resumable: Boolean) : LiveEvent
    data class GoAway(val timeLeftMs: Long?) : LiveEvent
    data class Usage(val totalTokens: Int) : LiveEvent
    data class Unknown(val raw: String) : LiveEvent
}
