package com.aura.aura_ui.zara

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.llm.GeminiThinkingWire
import kotlinx.coroutines.Dispatchers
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
     * Structured music recommendation helper: asks the configured AI model (or falls back cleanly)
     * to recommend one specific Tamil/appropriate song in `"Title" (Artist)` format plus a warm
     * natural voice line, so dependent follow-ups (`"... panni atha YouTube-la play pannu"` or
     * `"Athaye YouTube-la play pannu"`) have an exact playable song title.
     */
    suspend fun recommendSong(
        context: Context,
        userRequest: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
    ): SongSuggestion = withContext(Dispatchers.IO) {
        val tamilPrimary = ZaraConfigStore.isTamilPrimary(context)
        val brain = BrainChat.resolve(context)
        if (brain != null) {
            val prompt = buildString {
                appendLine(buildVoiceSystemPrompt(tamilPrimary, contextSummary = null))
                appendLine("TASK: Recommend ONE great Tamil (or matching user request) song that actually fits what the user asked for.")
                appendLine("Respond in 1-2 short warm spoken sentences, putting the exact song title in double quotes like \"Munbe Vaa\" followed by artist/movie (e.g., \"Munbe Vaa\" by AR Rahman).")
                if (recentTurns.isNotEmpty()) {
                    appendLine("Recent conversation (avoid repeating these if recently suggested):")
                    recentTurns.takeLast(4).forEach { (r, t) -> appendLine("- $r: ${t.take(160)}") }
                }
                append("User: $userRequest")
            }
            val aiReply = BrainChat.complete(brain, prompt, temperature = 0.7, httpClient = streamClient)
                ?.let { cleanForSpeech(it, tamilPrimary) }
                ?.takeIf { it.isNotBlank() }
            if (aiReply != null) {
                val extracted = VoiceSessionContext.extractRecommendedSongTitle(aiReply)
                return@withContext SongSuggestion(
                    spokenReply = aiReply,
                    songTitle = extracted ?: "Munbe Vaa AR Rahman",
                    artist = null,
                    providerModel = "${brain.endpoint.id}/${brain.modelId}",
                )
            }
        }
        // Offline / keyless graceful suggestion
        val fallbackReply = if (tamilPrimary) {
            "ஒரு நல்ல Tamil song suggest பண்றேன் — \"Munbe Vaa\" (AR Rahman, Sillunu Oru Kaadhal) கேட்டுப் பாருங்க!"
        } else {
            "I'd suggest \"Munbe Vaa\" by AR Rahman — it's a timeless Tamil melody."
        }
        SongSuggestion(
            spokenReply = fallbackReply,
            songTitle = "Munbe Vaa AR Rahman",
            artist = "AR Rahman",
            providerModel = "offline_fallback",
        )
    }

    data class SongSuggestion(
        val spokenReply: String,
        val songTitle: String,
        val artist: String?,
        val providerModel: String,
    )

    /**
     * Stream a conversational answer via SSE and invoke [onChunk] on each complete sentence.
     * Returns the full sanitized answer text, or null on error / empty stream (caller falls back to AgentCore).
     */
    suspend fun streamReply(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        contextSummary: String? = null,
        onChunk: suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val brain = BrainChat.resolve(context) ?: return@withContext null
        val tamilPrimary = ZaraConfigStore.isTamilPrimary(context)
        val systemPrompt = buildVoiceSystemPrompt(tamilPrimary, contextSummary)

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, msg) in recentTurns.takeLast(6)) {
                if (msg.isNotBlank()) put(JSONObject().put("role", role).put("content", msg.take(360)))
            }
            put(JSONObject().put("role", "user").put("content", userText))
        }

        val body = JSONObject().apply {
            put("model", brain.modelId)
            put("messages", messages)
            put("temperature", 0.5)
            put("max_tokens", 280)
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

        val ok = runCatching {
            streamClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "fast SSE HTTP ${resp.code}: ${resp.body?.string()?.take(200)}")
                    return@use false
                }
                val source = resp.body?.source() ?: return@use false
                while (!source.exhausted()) {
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
                fullReply.isNotEmpty()
            }
        }.onFailure {
            Log.w(TAG, "fast SSE failed: ${it.message}")
        }.getOrDefault(false)

        if (!ok || fullReply.isEmpty()) null else fullReply.toString()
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

    internal fun cleanForSpeech(text: String, tamilPrimary: Boolean): String {
        var s = text
            .replace(Regex("[*#`~>]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (tamilPrimary) {
            s = s.replace(NON_TAMIL_INDIC_REGEX, "").replace(Regex("\\s+"), " ").trim()
        }
        return s
    }

    private fun buildVoiceSystemPrompt(tamilPrimary: Boolean, contextSummary: String? = null): String = buildString {
        append("You are ZARA AI, a smart, fast, warm voice assistant created and founded by MOHANRAJ ")
        append("(Computer Science & Engineering graduate, AI Developer | Independent Creator | Technology Innovator from Pudukkottai, Tamil Nadu, India; ")
        append("Founder & Lead Architect – ZARA AI; GitHub: @Hexvora777; \"தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.\").\n")
        if (tamilPrimary) {
            append("LANGUAGE RULE: Understand formal Tamil, colloquial spoken Tamil (பேச்சு வழக்கு), English, and Tanglish effortlessly. ")
            append("Reply in natural everyday spoken Tamil mixed comfortably with common English words (e.g., 'உங்களுக்கு என்ன help வேணும்?', 'ஒரு நல்ல song suggest பண்றேன்.', 'Music play பண்ணவா?', 'Adhu super idea!'). ")
            append("AVOID stiff textbook Tamil words like 'ஒலிக்கச் செய்' or 'சேமிப்பகம்', repeated greetings, or unnecessary robotic confirmations. NEVER output Telugu, Malayalam, Kannada, or Hindi/Devanagari characters.\n")
        } else {
            append("LANGUAGE RULE: Understand formal Tamil, colloquial spoken Tamil (பேச்சு வழக்கு), English, and Tanglish effortlessly. Reply naturally in concise spoken English or Tamil matching the user.\n")
        }
        if (!contextSummary.isNullOrBlank()) {
            append("ACTIVE CONVERSATION CONTEXT: ").append(contextSummary).append('\n')
        }
        append("STYLE: Answer directly and accurately in 1 to 3 short conversational sentences suited for voice playback. If asked whether you understood ('purinjucha?'), confirm warmly referencing what they just said. Do not use markdown, bullet lists, or asterisks.")
    }
}
