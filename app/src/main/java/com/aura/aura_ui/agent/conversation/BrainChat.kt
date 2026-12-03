package com.aura.aura_ui.agent.conversation

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.llm.LlmEndpoint
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.agent.memory.EncryptedJsonStore
import com.aura.aura_ui.mcp.bridge.CustomEndpointStore
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The user's configured agent brain: which endpoint, which key, which model. */
data class Brain(val endpoint: LlmEndpoint, val apiKey: String, val modelId: String)

/**
 * Resolves and calls the AGENT'S OWN brain over plain OpenAI-compatible `/chat/completions` —
 * no Koog, no MCP, no tools, no ledger, no wake-lock.
 *
 * Extracted from [AgentBrainSummarizer], which pioneered this shape, so the conversation plane's
 * lightweight brain calls share one implementation of endpoint resolution and auth. Two copies
 * would drift the moment a new [AuthScheme] appears, and the failure would be a silent 401 in
 * whichever copy was forgotten.
 *
 * Every failure path returns null rather than throwing: these calls sit on a live voice session,
 * where an exception costs the user a turn.
 */
object BrainChat {

    private const val TAG = "BrainChat"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    enum class FailureKind {
        NONE,
        NOT_CONFIGURED,
        UNAUTHORIZED,
        RATE_LIMITED,
        SERVER_ERROR,
        NETWORK_ERROR,
        EMPTY_RESPONSE,
    }

    sealed interface BrainResult {
        data class Success(val text: String, val modelId: String) : BrainResult
        data class Failure(
            val kind: FailureKind,
            val message: String,
            val httpCode: Int? = null,
        ) : BrainResult
    }

    /** True only when Gemini has usable credentials and model configured. */
    fun isConfigured(context: Context): Boolean = resolve(context) != null

    /**
     * Phase 1.4 Gemini-Only resolution: resolves ONLY [LlmEndpointCatalog.GEMINI_ID] with its
     * encrypted API key and selected/default Gemini model. Never falls back to Groq/OpenAI/others.
     */
    fun resolve(context: Context): Brain? = runCatching {
        val store = ProviderKeyStore(context)
        val endpoints = LlmEndpointCatalog.BUILTINS
        resolveEndpointSpec(
            selectedId = LlmEndpointCatalog.GEMINI_ID,
            endpoints = endpoints,
            keyFor = { id -> store.getKey(id) },
            modelFor = { id -> store.getSelectedModel(id) },
        )
    }.getOrNull()

    internal fun resolveEndpointSpec(
        selectedId: String,
        endpoints: List<LlmEndpoint>,
        keyFor: (String) -> String?,
        modelFor: (String) -> String?,
    ): Brain? {
        // Strict Gemini-only architecture: ignore selected non-Gemini providers and never fail over.
        val gemini = endpoints.firstOrNull { it.id == LlmEndpointCatalog.GEMINI_ID } ?: return null
        val apiKey = keyFor(LlmEndpointCatalog.GEMINI_ID)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val modelId = modelFor(LlmEndpointCatalog.GEMINI_ID)?.trim()?.takeIf { it.isNotEmpty() }
            ?: gemini.defaultModelId.trim().takeIf { it.isNotEmpty() }
            ?: return null
        return Brain(gemini, apiKey, modelId)
    }

    fun userFacingFailureMessage(kind: FailureKind, tamil: Boolean): String = when (kind) {
        FailureKind.NOT_CONFIGURED -> if (tamil) {
            "Gemini API key இன்னும் set பண்ணல. Settings → API keys-ல Gemini key add பண்ணுங்க."
        } else {
            "Gemini API key is not configured. Please add your Gemini API key in Settings → API keys."
        }
        FailureKind.UNAUTHORIZED -> if (tamil) {
            "Gemini API key invalid அல்லது expire ஆயிடுச்சு. Settings → API keys-ல check பண்ணுங்க."
        } else {
            "Gemini rejected the API key. Please verify your Gemini API key in Settings."
        }
        FailureKind.RATE_LIMITED -> if (tamil) {
            "Gemini quota அல்லது rate limit ஆச்சு. கொஞ்ச நேரம் கழிச்சு retry பண்ணுங்க."
        } else {
            "Gemini is rate limited right now. Please wait a moment and try again."
        }
        FailureKind.SERVER_ERROR -> if (tamil) {
            "Gemini server-ல temporary problem இருக்கு. மீண்டும் முயற்சி பண்ணுங்க."
        } else {
            "Gemini returned a temporary server error. Please try again."
        }
        FailureKind.NETWORK_ERROR, FailureKind.NONE -> if (tamil) {
            "இப்போ Gemini connect ஆகல. Internet check பண்ணி மீண்டும் முயற்சி பண்ணுங்க."
        } else {
            "Unable to reach Gemini right now. Please check your internet connection and try again."
        }
        FailureKind.EMPTY_RESPONSE -> if (tamil) {
            "Gemini பதில் கொடுக்கல. மீண்டும் கேளுங்க."
        } else {
            "Gemini returned an empty response. Please try again."
        }
    }

    /** One chat/completions turn. Returns the assistant text, or null on any failure. */
    suspend fun complete(
        brain: Brain,
        prompt: String,
        temperature: Double,
        httpClient: OkHttpClient,
    ): String? = completeMessages(
        brain = brain,
        messages = listOf("user" to prompt),
        systemPrompt = null,
        temperature = temperature,
        maxTokens = null,
        httpClient = httpClient,
    )

    /** Multi-turn chat/completions request preserving system instruction and recent history. */
    suspend fun completeMessages(
        brain: Brain,
        messages: List<Pair<String, String>>,
        systemPrompt: String? = null,
        temperature: Double = 0.5,
        maxTokens: Int? = null,
        httpClient: OkHttpClient,
    ): String? = when (val res = completeMessagesDetailed(brain, messages, systemPrompt, temperature, maxTokens, httpClient)) {
        is BrainResult.Success -> res.text
        is BrainResult.Failure -> null
    }

    /** Multi-turn completion returning explicit [BrainResult] diagnostics on auth/rate/network failures. */
    suspend fun completeMessagesDetailed(
        brain: Brain,
        messages: List<Pair<String, String>>,
        systemPrompt: String? = null,
        temperature: Double = 0.5,
        maxTokens: Int? = null,
        httpClient: OkHttpClient,
    ): BrainResult = withContext(Dispatchers.IO) {
        val jsonMessages = JSONArray().apply {
            systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let {
                put(JSONObject().put("role", "system").put("content", it))
            }
            for ((role, content) in messages) {
                if (content.isNotBlank()) {
                    put(JSONObject().put("role", role).put("content", content))
                }
            }
        }
        val body = JSONObject().apply {
            put("model", brain.modelId)
            put("messages", jsonMessages)
            put("temperature", temperature)
            maxTokens?.let { put("max_tokens", it) }
            // Gemini thinks at its model default when no level is sent, which on 3.x can outlast
            // the lane's 15 s timeout. The agent lane already pins "low" (GeminiThinkingConfig).
            if (brain.modelId.lowercase().contains("gemini")) {
                val thinking = if (com.aura.aura_ui.agent.llm.GeminiThinkingWire.usesThinkingLevel(brain.modelId)) {
                    JSONObject().put("thinking_level", "low")
                } else {
                    JSONObject().put("thinking_budget", 0)
                }
                put("extra_body", JSONObject().put("google", JSONObject().put("thinking_config", thinking)))
            }
        }.toString()
        val startedAt = System.currentTimeMillis()
        Log.i(TAG, "brain call → ${brain.endpoint.id}/${brain.modelId}, ${messages.size} messages (${body.length} chars)")
        val builder = Request.Builder()
            .url(brain.endpoint.baseUrl.trimEnd('/') + brain.endpoint.chatCompletionsPath)
            .post(body.toRequestBody(JSON_MEDIA))
        if (brain.apiKey.isNotBlank()) builder.header("Authorization", "Bearer ${brain.apiKey}")
        val call: Call = httpClient.newCall(builder.build())
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val why = runCatching { resp.body?.string().orEmpty() }.getOrDefault("").take(400)
                    Log.w(TAG, "brain HTTP ${resp.code} (${brain.endpoint.id}/${brain.modelId}): $why")
                    val kind = when (resp.code) {
                        401, 403 -> FailureKind.UNAUTHORIZED
                        429 -> FailureKind.RATE_LIMITED
                        in 500..599 -> FailureKind.SERVER_ERROR
                        else -> FailureKind.NETWORK_ERROR
                    }
                    return@withContext BrainResult.Failure(kind, why.ifBlank { "HTTP ${resp.code}" }, resp.code)
                }
                Log.i(TAG, "brain HTTP ${resp.code} in ${System.currentTimeMillis() - startedAt} ms")
                val text = JSONObject(resp.body?.string().orEmpty())
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content")?.takeIf { it.isNotBlank() }
                if (text != null) {
                    BrainResult.Success(text, brain.modelId)
                } else {
                    BrainResult.Failure(FailureKind.EMPTY_RESPONSE, "Empty response content", resp.code)
                }
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "brain call failed after ${System.currentTimeMillis() - startedAt} ms: $e")
            BrainResult.Failure(FailureKind.NETWORK_ERROR, e.message ?: e::class.simpleName.orEmpty())
        } finally {
            cancelHook?.dispose()
        }
    }

    /**
     * Default client for brain calls.
     *
     * The read timeout matters more here than anywhere else in the app: this call sits between
     * the user speaking and AURA replying, so an unreachable provider is heard as AURA going
     * silent. Short enough that a dead endpoint degrades to a spoken apology rather than a hang.
     */
    fun defaultClient(readTimeoutSeconds: Long = 30): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
        .build()
}
