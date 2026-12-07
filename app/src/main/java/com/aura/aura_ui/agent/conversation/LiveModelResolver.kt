package com.aura.aura_ui.agent.conversation

import android.util.Log
import com.aura.aura_ui.voice.live.LiveErrorClassifier
import com.aura.aura_ui.voice.live.LiveFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Dynamic resolver for Gemini models exposed by the user's API key via Google `v1beta/models`.
 *
 * Replaces static model lock-in with verified runtime lookup of models supporting
 * `bidiGenerateContent`, while preserving explicit typed failure reporting (auth, quota,
 * network unreachable, unsupported key/model) and per-session rejected-model blacklisting.
 */
object LiveModelResolver {
    private val json = Json { ignoreUnknownKeys = true }
    private val defaultClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private const val CACHE_TTL_MS = 10 * 60_000L

    data class LiveModelSpec(
        val modelName: String,
        val displayLabel: String,
        val supportsThinking: Boolean,
        val supportsNonBlockingTools: Boolean,
    )

    sealed interface LiveModelResolution {
        data class Success(
            val selected: LiveModelSpec,
            val supportedModels: List<LiveModelSpec>,
        ) : LiveModelResolution

        data class Failure(val failure: LiveFailure) : LiveModelResolution
    }

    private data class CachedEntry(
        val fetchedAtMs: Long,
        val models: List<String>,
    )

    private val cache = ConcurrentHashMap<String, CachedEntry>()
    private val rejectedByKey = ConcurrentHashMap<String, MutableSet<String>>()

    private fun keyFingerprint(apiKey: String): String =
        apiKey.hashCode().toString()

    fun invalidate(apiKey: String? = null) {
        if (apiKey == null) {
            cache.clear()
            rejectedByKey.clear()
        } else {
            val fp = keyFingerprint(apiKey)
            cache.remove(fp)
            rejectedByKey.remove(fp)
        }
    }

    fun markModelRejected(apiKey: String, modelName: String) {
        val norm = normalizeModelName(modelName)
        rejectedByKey.computeIfAbsent(keyFingerprint(apiKey)) { ConcurrentHashMap.newKeySet() }.add(norm)
    }

    fun normalizeModelName(modelName: String): String {
        val trimmed = modelName.trim()
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    /**
     * Rank supported `bidiGenerateContent` models discovered from Google's `ListModels` API.
     * Prioritizes current flagship Gemini Live native-audio models (4 Live -> 3.8 Live ->
     * 2.5 Flash Native Audio -> other bidi models). Never fabricates unsupported text-only models.
     */
    fun rankLiveModels(
        rawModelNames: List<String>,
        preferExtendedThinking: Boolean = false,
        excluded: Set<String> = emptySet(),
    ): List<LiveModelSpec> {
        val normExcluded = excluded.map(::normalizeModelName).toSet()
        val unique = rawModelNames
            .map(::normalizeModelName)
            .filter { it.isNotBlank() && it !in normExcluded }
            .distinct()

        fun tier(name: String): Int {
            val id = name.removePrefix("models/").lowercase()
            return when {
                id == "gemini-4-live" || id.startsWith("gemini-4-live-") -> 10
                preferExtendedThinking && id.contains("3.8-live") && id.contains("extended-thinking") -> 18
                id == "gemini-3.8-live" || id.startsWith("gemini-3.8-live-") -> if (id.contains("extended-thinking")) 24 else 20
                id.startsWith("gemini-3") && id.contains("live") -> 28
                id.contains("2.5-flash-native-audio") && id.contains("latest") -> 30
                id.contains("2.5-flash-native-audio") -> 35
                id.contains("native-audio") -> 40
                id.contains("live") -> 45
                else -> 60
            }
        }

        return unique
            .sortedWith(compareBy<String> { tier(it) }.thenBy { it })
            .map { fullName ->
                val short = fullName.removePrefix("models/").lowercase()
                val supportsNonBlocking = short.contains("gemini-4-live") || short.contains("3.8-live")
                val supportsThinking = short.contains("extended-thinking") ||
                    short.contains("gemini-4-live") ||
                    short.contains("thinking")
                LiveModelSpec(
                    modelName = fullName,
                    displayLabel = formatDisplayName(fullName),
                    supportsThinking = supportsThinking,
                    supportsNonBlockingTools = supportsNonBlocking,
                )
            }
    }

    fun formatDisplayName(modelName: String): String {
        val id = modelName.removePrefix("models/")
        return when {
            id.contains("gemini-4-live", ignoreCase = true) -> "Gemini 4 Live"
            id.contains("gemini-3.8-live-extended-thinking", ignoreCase = true) -> "Gemini 3.8 Live (Extended Thinking)"
            id.contains("gemini-3.8-live", ignoreCase = true) -> "Gemini 3.8 Live"
            id.contains("native-audio", ignoreCase = true) -> "Gemini 2.5 Native Audio Live ($id)"
            else -> id
        }
    }

    /**
     * Resolve the highest-priority `bidiGenerateContent` model supported by [apiKey].
     * Surfaces exact [LiveFailure] on auth failure, quota exhaustion, offline state, or empty list.
     */
    suspend fun resolveLiveModel(
        apiKey: String,
        preferExtendedThinking: Boolean = false,
        client: OkHttpClient = defaultClient,
        forceRefresh: Boolean = false,
        baseUrl: String = "https://generativelanguage.googleapis.com",
    ): LiveModelResolution = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext LiveModelResolution.Failure(LiveErrorClassifier.noApiKey())
        }
        val fp = keyFingerprint(apiKey)
        val now = System.currentTimeMillis()
        val cached = cache[fp]?.takeIf { !forceRefresh && (now - it.fetchedAtMs) <= CACHE_TTL_MS }

        val bidiModels: List<String> = if (cached != null) {
            cached.models
        } else {
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/v1beta/models?key=$apiKey&pageSize=1000")
                .get()
                .build()
            val fetched = try {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val parsedErr = extractApiError(body)
                        val failure = LiveErrorClassifier.classifyApiError(
                            code = parsedErr?.first ?: resp.code,
                            status = parsedErr?.second,
                            message = parsedErr?.third ?: body.ifBlank { resp.message },
                        )
                        Log.w("LiveModelResolver", "Model discovery failed: ${failure.technicalDetail}")
                        return@withContext LiveModelResolution.Failure(failure)
                    }
                    parseModelsForMethod(body, "bidiGenerateContent")
                }
            } catch (t: Throwable) {
                val failure = LiveErrorClassifier.classifyThrowable(t)
                Log.w("LiveModelResolver", "Model discovery network failure: ${failure.technicalDetail}")
                return@withContext LiveModelResolution.Failure(failure)
            }
            cache[fp] = CachedEntry(now, fetched)
            fetched
        }

        val excluded = rejectedByKey[fp].orEmpty()
        val ranked = rankLiveModels(bidiModels, preferExtendedThinking, excluded)
        val chosen = ranked.firstOrNull()
        if (chosen == null) {
            val reason = if (bidiModels.isEmpty()) {
                "no_bidiGenerateContent_models_returned"
            } else {
                "all_bidi_models_rejected(${bidiModels.joinToString()})"
            }
            return@withContext LiveModelResolution.Failure(LiveErrorClassifier.modelUnsupported(reason))
        }
        LiveModelResolution.Success(chosen, ranked)
    }

    /**
     * Legacy convenience helper used by `GeminiVoicePreview` and `listModels` callers.
     */
    suspend fun listModels(
        apiKey: String,
        method: String,
        client: OkHttpClient = defaultClient,
        baseUrl: String = "https://generativelanguage.googleapis.com",
    ): List<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext emptyList()
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/v1beta/models?key=$apiKey&pageSize=1000")
                .get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList<String>()
                parseModelsForMethod(resp.body?.string().orEmpty(), method)
            }
        }.getOrElse {
            Log.w("LiveModelResolver", "listModels($method) failed: ${it.message}")
            emptyList()
        }
    }

    internal fun parseModelsForMethod(rawJson: String, method: String): List<String> {
        val models = json.parseToJsonElement(rawJson)
            .jsonObject["models"]?.jsonArray ?: return emptyList()
        return models.mapNotNull { m ->
            val o = m.jsonObject
            val methods = o["supportedGenerationMethods"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            o["name"]?.jsonPrimitive?.contentOrNull?.takeIf { method in methods }
        }
    }

    private fun extractApiError(rawJson: String): Triple<Int?, String?, String>? = runCatching {
        val err = json.parseToJsonElement(rawJson).jsonObject["error"]?.jsonObject ?: return null
        val code = err["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val status = err["status"]?.jsonPrimitive?.contentOrNull
        val msg = err["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        Triple(code, status, msg)
    }.getOrNull()
}
