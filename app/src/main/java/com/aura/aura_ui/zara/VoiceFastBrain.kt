package com.aura.aura_ui.zara

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.llm.GeminiThinkingWire
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Ultra-fast streaming conversational voice route for Zara AI.
 *
 * Bypasses the heavy multi-tool Koog agent setup when the user is simply asking a conversational
 * question (no app launch, search, call, alarm, message, or device automation required), streams
 * tokens via OpenAI-compatible SSE (`stream: true`), and emits completed sentence chunks immediately
 * so Android TTS begins speaking in < 1 second.
 */
object VoiceFastBrain {

    private const val TAG = "VoiceFastBrain"
    private const val MAX_RECENT_TURNS = 8
    private const val MAX_TURN_CHARS = 500
    private const val FAST_MAX_TOKENS = 420
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val NON_TAMIL_INDIC_REGEX = Regex("[\\u0900-\\u0B7F\\u0C00-\\u0D7F]+")

    internal val streamClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * True when [rawText] is conversational QA/chat or a music/topic recommendation that needs no
     * phone automation, settings, call, or app-launch tools.
     * Uses [VoiceIntelligenceEngine] rather than brittle keyword blacklists (so conversational Tamil/
     * Tanglish using "pannu" like `"Enakku oru nalla Tamil song suggest pannu"` stays fast & natural!).
     */
    fun isPureConversationalQuery(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty() || clean.length > 350 || clean.startsWith("/")) return false
        val analysis = VoiceIntelligenceEngine.analyze(clean)
        if (analysis.subTasks.isEmpty()) return false
        return analysis.subTasks.all {
            it.intent == ZaraIntent.CONVERSATION ||
                it.intent == ZaraIntent.QUESTION_ANSWER ||
                it.intent == ZaraIntent.RECOMMEND_MUSIC
        }
    }

    /**
     * Structured music recommendation helper: asks Gemini to recommend one matching song in
     * `"Title" (Artist)` format. Never invents hardcoded offline fallback songs when Gemini
     * is unconfigured or unreachable — surfaces an honest unavailability error instead.
     */
    suspend fun recommendSong(
        context: Context,
        userRequest: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
    ): SongSuggestion = withContext(Dispatchers.IO) {
        val replyMode = ZaraLanguagePolicy.resolveReplyMode(context, userRequest)
        val tamilMix = replyMode == ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
        val brain = BrainChat.resolve(context)
            ?: return@withContext SongSuggestion(
                spokenReply = BrainChat.userFacingFailureMessage(BrainChat.FailureKind.NOT_CONFIGURED, tamilMix),
                songTitle = null,
                artist = null,
                providerModel = "gemini_not_configured",
                isError = true,
            )
        val sysPrompt = buildString {
            appendLine(ZaraLanguagePolicy.buildConversationalSystemPrompt(replyMode, contextSummary = contextSummary))
            appendLine("TASK: Recommend ONE great Tamil (or matching user request) song that actually fits what the user asked for.")
            append("Respond in 1-2 short warm spoken sentences, putting the exact song title in double quotes followed by artist/movie.")
        }
        val historyMessages = recentTurns.takeLast(MAX_RECENT_TURNS)
            .filter { it.second.isNotBlank() }
            .map { (r, t) -> r to t.take(MAX_TURN_CHARS) } + ("user" to userRequest)
        when (
            val result = BrainChat.completeMessagesDetailed(
                brain = brain,
                messages = historyMessages,
                systemPrompt = sysPrompt,
                temperature = 0.7,
                maxTokens = FAST_MAX_TOKENS,
                httpClient = streamClient,
            )
        ) {
            is BrainChat.BrainResult.Success -> {
                val aiReply = cleanForSpeech(result.text, tamilMix).takeIf { it.isNotBlank() }
                    ?: return@withContext SongSuggestion(
                        spokenReply = BrainChat.userFacingFailureMessage(BrainChat.FailureKind.EMPTY_RESPONSE, tamilMix),
                        songTitle = null,
                        artist = null,
                        providerModel = "${brain.endpoint.id}/${brain.modelId}",
                        isError = true,
                    )
                val extracted = VoiceSessionContext.extractRecommendedSongTitle(aiReply)
                SongSuggestion(
                    spokenReply = aiReply,
                    songTitle = extracted,
                    artist = null,
                    providerModel = "${brain.endpoint.id}/${brain.modelId}",
                    isError = false,
                )
            }
            is BrainChat.BrainResult.Failure -> SongSuggestion(
                spokenReply = BrainChat.userFacingFailureMessage(result.kind, tamilMix),
                songTitle = null,
                artist = null,
                providerModel = "${brain.endpoint.id}/${brain.modelId}",
                isError = true,
            )
        }
    }

    data class SongSuggestion(
        val spokenReply: String,
        val songTitle: String?,
        val artist: String?,
        val providerModel: String,
        val isError: Boolean = false,
    )

    /**
     * Multi-turn non-streaming conversational completion returning explicit [BrainChat.BrainResult].
     */
    suspend fun replyDetailed(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
    ): BrainChat.BrainResult = withContext(Dispatchers.IO) {
        val brain = BrainChat.resolve(context)
            ?: return@withContext BrainChat.BrainResult.Failure(
                BrainChat.FailureKind.NOT_CONFIGURED,
                "Gemini API key not configured",
            )
        val replyMode = ZaraLanguagePolicy.resolveReplyMode(context, userText)
        val tamilPrimary = replyMode == ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
        val systemPrompt = ZaraLanguagePolicy.buildConversationalSystemPrompt(
            mode = replyMode,
            contextSummary = contextSummary,
            detailedRequested = ZaraLanguagePolicy.isExplanationRequest(userText),
        )
        val historyMessages = recentTurns.takeLast(MAX_RECENT_TURNS)
            .filter { it.second.isNotBlank() }
            .map { (r, m) -> r to m.take(MAX_TURN_CHARS) } + ("user" to userText)
        when (
            val res = BrainChat.completeMessagesDetailed(
                brain = brain,
                messages = historyMessages,
                systemPrompt = systemPrompt,
                temperature = 0.5,
                maxTokens = FAST_MAX_TOKENS,
                httpClient = streamClient,
            )
        ) {
            is BrainChat.BrainResult.Success -> {
                val cleaned = cleanForSpeech(res.text, tamilPrimary).takeIf { it.isNotBlank() }
                if (cleaned != null) {
                    BrainChat.BrainResult.Success(cleaned, brain.modelId)
                } else {
                    BrainChat.BrainResult.Failure(BrainChat.FailureKind.EMPTY_RESPONSE, "Empty cleaned response")
                }
            }
            is BrainChat.BrainResult.Failure -> res
        }
    }

    suspend fun reply(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
    ): String? = when (val res = replyDetailed(context, userText, recentTurns, contextSummary)) {
        is BrainChat.BrainResult.Success -> res.text
        is BrainChat.BrainResult.Failure -> null
    }

    /**
     * Stream a conversational answer via Gemini SSE and return explicit [BrainChat.BrainResult].
     */
    suspend fun streamReplyDetailed(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
        onChunk: suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit,
    ): BrainChat.BrainResult = withContext(Dispatchers.IO) {
        val brain = BrainChat.resolve(context)
            ?: return@withContext BrainChat.BrainResult.Failure(
                BrainChat.FailureKind.NOT_CONFIGURED,
                "Gemini API key not configured",
            )
        val replyMode = ZaraLanguagePolicy.resolveReplyMode(context, userText)
        val tamilPrimary = replyMode == ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX
        val systemPrompt = ZaraLanguagePolicy.buildConversationalSystemPrompt(
            mode = replyMode,
            contextSummary = contextSummary,
            detailedRequested = ZaraLanguagePolicy.isExplanationRequest(userText),
        )

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, msg) in recentTurns.takeLast(MAX_RECENT_TURNS)) {
                if (msg.isNotBlank()) put(JSONObject().put("role", role).put("content", msg.take(MAX_TURN_CHARS)))
            }
            put(JSONObject().put("role", "user").put("content", userText))
        }

        val body = JSONObject().apply {
            put("model", brain.modelId)
            put("messages", messages)
            put("temperature", 0.5)
            put("max_tokens", FAST_MAX_TOKENS)
            put("stream", true)
            if (brain.modelId.lowercase(Locale.ROOT).contains("gemini")) {
                val thinking = if (GeminiThinkingWire.usesThinkingLevel(brain.modelId)) {
                    JSONObject().put("thinking_level", "low")
                } else {
                    JSONObject().put("thinking_budget", 0)
                }
                put("extra_body", JSONObject().put("google", JSONObject().put("thinking_config", thinking)))
            }
        }.toString()

        val url = brain.endpoint.baseUrl.trimEnd('/') + brain.endpoint.chatCompletionsPath
        val reqBuilder = Request.Builder().url(url).post(body.toRequestBody(JSON_MEDIA))
        if (brain.apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${brain.apiKey}")

        val fullReply = StringBuilder()
        val sentenceBuf = StringBuilder()
        var chunkIndex = 0

        suspend fun flushSentence(force: Boolean) {
            val raw = sentenceBuf.toString()
            val cleaned = cleanForSpeech(raw, tamilPrimary)
            if (!force) {
                val cutIdx = findSentenceBoundary(raw)
                if (cutIdx < 0) return
                val head = cleanForSpeech(raw.substring(0, cutIdx + 1), tamilPrimary)
                val tail = raw.substring(cutIdx + 1)
                sentenceBuf.setLength(0)
                sentenceBuf.append(tail)
                if (head.isNotEmpty()) {
                    if (fullReply.isNotEmpty()) fullReply.append(' ')
                    fullReply.append(head)
                    onChunk(head, chunkIndex == 0, fullReply.toString())
                    chunkIndex++
                }
                return
            }
            sentenceBuf.setLength(0)
            if (cleaned.isNotEmpty()) {
                if (fullReply.isNotEmpty()) fullReply.append(' ')
                fullReply.append(cleaned)
                onChunk(cleaned, chunkIndex == 0, fullReply.toString())
                chunkIndex++
            }
        }

        val call = streamClient.newCall(reqBuilder.build())
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        var failureKind: BrainChat.FailureKind? = null
        var failureDetail = ""
        var failureCode: Int? = null
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val code = resp.code
                    val why = runCatching { resp.body?.string()?.take(240) }.getOrNull().orEmpty()
                    Log.w(TAG, "fast SSE HTTP $code: $why")
                    failureCode = code
                    failureDetail = why.ifBlank { "HTTP $code" }
                    failureKind = when (code) {
                        401, 403 -> BrainChat.FailureKind.UNAUTHORIZED
                        429 -> BrainChat.FailureKind.RATE_LIMITED
                        in 500..599 -> BrainChat.FailureKind.SERVER_ERROR
                        else -> BrainChat.FailureKind.NETWORK_ERROR
                    }
                    return@use
                }
                val source = resp.body?.source() ?: run {
                    failureKind = BrainChat.FailureKind.EMPTY_RESPONSE
                    return@use
                }
                while (!source.exhausted()) {
                    coroutineContext.ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload == "[DONE]") break
                    if (payload.isEmpty()) continue
                    val delta = parseSseDelta(payload)
                    if (!delta.isNullOrEmpty()) {
                        sentenceBuf.append(delta)
                        flushSentence(force = false)
                    }
                }
                flushSentence(force = true)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "fast SSE failed: ${e.message}")
            failureKind = BrainChat.FailureKind.NETWORK_ERROR
            failureDetail = e.message ?: "network_error"
        } finally {
            cancelHook?.dispose()
        }

        if (failureKind != null) {
            BrainChat.BrainResult.Failure(failureKind!!, failureDetail, failureCode)
        } else if (fullReply.isEmpty()) {
            BrainChat.BrainResult.Failure(BrainChat.FailureKind.EMPTY_RESPONSE, "Empty stream")
        } else {
            BrainChat.BrainResult.Success(fullReply.toString(), brain.modelId)
        }
    }

    suspend fun streamReply(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
        onChunk: suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit,
    ): String? = when (val res = streamReplyDetailed(context, userText, recentTurns, contextSummary, onChunk)) {
        is BrainChat.BrainResult.Success -> res.text
        is BrainChat.BrainResult.Failure -> null
    }

    internal fun parseSseDelta(jsonPayload: String): String? = runCatching {
        val obj = JSONObject(jsonPayload)
        val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return@runCatching null
        choice.optJSONObject("delta")?.optString("content")?.takeIf { it.isNotEmpty() }
            ?: choice.optJSONObject("message")?.optString("content")?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    internal fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '।' || ch == '\n') {
                // Require at least a tiny meaningful phrase (>= 8 chars) before breaking on '.'
                if (i >= 8) return i
            } else if ((ch == ',' || ch == ';') && i >= 65) {
                return i
            }
        }
        return -1
    }

    internal fun cleanForSpeech(text: String, tamilPrimary: Boolean): String =
        ZaraLanguagePolicy.cleanForTextAndVoice(text, disallowNonTamilIndic = tamilPrimary)

    private fun buildVoiceSystemPrompt(tamilPrimary: Boolean, contextSummary: String? = null): String =
        ZaraLanguagePolicy.buildConversationalSystemPrompt(
            mode = if (tamilPrimary) ZaraLanguagePolicy.ReplyMode.TAMIL_ENGLISH_MIX else ZaraLanguagePolicy.ReplyMode.ENGLISH,
            contextSummary = contextSummary,
        )
}
