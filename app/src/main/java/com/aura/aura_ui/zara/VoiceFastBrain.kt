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

    private val streamClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val ACTION_OR_LIVE_KEYWORDS = listOf(
        // App launch / UI control / Search / Media
        "open", "launch", "close", "exit", "app", "browser", "chrome", "google",
        "youtube", "whatsapp", "instagram", "facebook", "telegram", "chatgpt", "gemini",
        "claude", "perplexity", "spotify", "maps", "settings", "play store", "gallery",
        "search", "find", "browse", "website", "url", "link", "screen", "tap", "click",
        "scroll", "type", "enter", "download", "upload", "install", "uninstall", "share",
        "save", "copy", "paste", "edit", "delete", "remove", "clear", "read notification",
        // Calls / Messages / Email
        "call", "dial", "phone", "ring", "message", "msg", "sms", "text", "email",
        "mail", "reply", "send", "notification", "notifications", "contact", "number",
        // Device / Utility / Navigation / Commerce / Real-time info
        "alarm", "timer", "reminder", "schedule", "calendar", "meeting", "torch",
        "flashlight", "volume", "brightness", "wifi", "wi-fi", "bluetooth", "hotspot",
        "airplane", "dnd", "silent", "mute", "battery", "storage", "file", "pdf",
        "photo", "image", "camera", "selfie", "screenshot", "navigate", "route",
        "direction", "uber", "rapido", "ola", "swiggy", "zomato", "order", "book",
        "buy", "pay", "transfer", "upi", "weather", "news", "score", "price", "rate",
        "stock", "live",
        // Tamil / Tanglish action verbs & colloquial பேச்சு வழக்கு keywords
        "திற", "ஓபன்", "மூடு", "தேடு", "ஆப்", "ஸ்கிரீன்", "அனுப்பு", "பண்ணு", "பண்ண", "பண்ற",
        "போடு", "காட்டு", "கால்", "போன்", "அழை", "கூப்பிடு", "கூப்டு", "பேசு", "மெசேஜ்", "வாட்ஸ்அப்",
        "நோட்டிபிகேஷன்", "அலாரம்", "டைமர்", "பேட்டரி", "வால்யூம்", "வைஃபை", "புளூடூத்",
        "கேமரா", "ஃபோட்டோ", "ஆர்டர்", "புக்", "மழை", "வானிலை", "செய்தி", "விலை",
        "pannu", "panna", "panra", "pannunga", "podu", "podunga", "thira", "anuppu", "thedu", "kaattu",
    )

    /**
     * True only when [rawText] is purely conversational QA/chat that needs no phone tools,
     * device state, app launches, or web browsing.
     */
    fun isPureConversationalQuery(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty() || clean.length > 350 || clean.startsWith("/")) return false
        val lower = clean.lowercase(Locale.ROOT)
        return ACTION_OR_LIVE_KEYWORDS.none { kw ->
            val escaped = Regex.escape(kw)
            if (kw.any { it in '\u0B80'..'\u0BFF' }) {
                lower.contains(kw)
            } else {
                Regex("\\b$escaped\\b", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            }
        }
    }

    /**
     * Stream a conversational answer via SSE and invoke [onChunk] on each complete sentence.
     * Returns the full sanitized answer text, or null on error / empty stream (caller falls back to AgentCore).
     */
    suspend fun streamReply(
        context: Context,
        userText: String,
        recentTurns: List<Pair<String, String>> = emptyList(),
        onChunk: suspend (chunk: String, isFirst: Boolean, fullSoFar: String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val brain = BrainChat.resolve(context) ?: return@withContext null
        val tamilPrimary = ZaraConfigStore.isTamilPrimary(context)
        val systemPrompt = buildVoiceSystemPrompt(tamilPrimary)

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, msg) in recentTurns.takeLast(4)) {
                if (msg.isNotBlank()) put(JSONObject().put("role", role).put("content", msg.take(300)))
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

    private fun buildVoiceSystemPrompt(tamilPrimary: Boolean): String = buildString {
        append("You are ZARA AI, a smart, fast, warm voice assistant created and founded by MOHANRAJ ")
        append("(Computer Science & Engineering graduate, AI Developer | Independent Creator | Technology Innovator from Pudukkottai, Tamil Nadu, India; ")
        append("Founder & Lead Architect – ZARA AI; GitHub: @Hexvora777; \"தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.\").\n")
        if (tamilPrimary) {
            append("LANGUAGE RULE: Understand formal Tamil, colloquial spoken Tamil (பேச்சு வழக்கு), English, and Tanglish effortlessly. ")
            append("Reply in natural everyday spoken Tamil mixed comfortably with common English words, just like people in Tamil Nadu actually speak (e.g., 'Music play பண்ணவா?', 'Wi-Fi on பண்ணிட்டேன்', 'Adhu super idea!'). ")
            append("AVOID stiff textbook Tamil words like 'ஒலிக்கச் செய்' or 'சேமிப்பகம்'. NEVER output Telugu, Malayalam, Kannada, or Hindi/Devanagari characters.\n")
        } else {
            append("LANGUAGE RULE: Understand formal Tamil, colloquial spoken Tamil (பேச்சு வழக்கு), English, and Tanglish effortlessly. Reply naturally in concise spoken English or Tamil matching the user.\n")
        }
        append("STYLE: Give direct, accurate answers in 2 to 4 short conversational sentences suited for voice playback. Do not use markdown formatting, bullet lists, or asterisks.")
    }
}
