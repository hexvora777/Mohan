package com.aura.aura_ui.zara

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.ContactsContract
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.llm.GeminiThinkingWire
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.StandbyWakeListener
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * High-accuracy multimodal speech & wake-word transcriber for ZARA AI.
 *
 * Uses the user's own already-configured AI provider (Gemini native audio `generateContent`,
 * Groq `whisper-large-v3-turbo`, or OpenAI `whisper-1`) on raw PCM audio captured silently by
 * [MicStream] + Silero VAD, eliminating Google `SpeechRecognizer` system "toi toi" chimes and
 * accurately recognizing Tamil (including colloquial பேச்சு வழக்கு), English, Tanglish, and saved
 * contact display names.
 */
object AudioTranscriber {

    private const val TAG = "AudioTranscriber"
    private const val GEMINI_DEFAULT_AUDIO_MODEL = "gemini-2.5-flash"
    private const val HINT_CACHE_TTL_MS = 60_000L
    private const val MAX_CONTACT_HINTS = 80
    private const val MIN_SPEECH_RMS = 0.006f

    private val SILENCE_HALLUCINATIONS = setOf(
        "thank you", "thank you for watching", "thanks for watching", "you", "bye",
        "subtitles by", "amara.org", "நன்றி", "music", "(inaudible)", "[inaudible]",
        "(silence)", "[silence]", "inaudible", "silence", "...", "okay", "hmm",
    )

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val WAV_MEDIA = "audio/wav".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private sealed interface AudioProvider {
        data class Gemini(val apiKey: String, val modelId: String) : AudioProvider
        data class Groq(val apiKey: String) : AudioProvider
        data class OpenAi(val apiKey: String) : AudioProvider
    }

    @Volatile private var cachedHints: List<String> = emptyList()
    @Volatile private var cachedHintsAtMs: Long = 0L

    private val providerCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val COOLDOWN_AUTH_MS = 120_000L
    private const val COOLDOWN_RATE_LIMIT_MS = 35_000L

    private fun providerKey(provider: AudioProvider): String = when (provider) {
        is AudioProvider.Gemini -> "gemini"
        is AudioProvider.Groq -> "groq"
        is AudioProvider.OpenAi -> "openai"
    }

    private fun isCooledDown(provider: AudioProvider): Boolean =
        System.currentTimeMillis() < (providerCooldownUntil[providerKey(provider)] ?: 0L)

    private fun noteHttpError(provider: AudioProvider, httpCode: Int) {
        val cooldown = when {
            httpCode == 401 || httpCode == 403 -> COOLDOWN_AUTH_MS
            httpCode == 429 || httpCode >= 500 -> COOLDOWN_RATE_LIMIT_MS
            else -> 0L
        }
        if (cooldown > 0L) {
            providerCooldownUntil[providerKey(provider)] = System.currentTimeMillis() + cooldown
        }
    }

    /** True when a multimodal STT backend key AND active internet connection are available. */
    fun isAvailable(context: Context): Boolean =
        orderedProviders(context).any { !isCooledDown(it) } && hasNetwork(context)

    private fun orderedProviders(context: Context): List<AudioProvider> = runCatching {
        val list = mutableListOf<AudioProvider>()
        val brain = BrainChat.resolve(context)
        if (brain != null && brain.apiKey.isNotBlank()) {
            when (brain.endpoint.id) {
                LlmEndpointCatalog.GEMINI_ID -> list += AudioProvider.Gemini(brain.apiKey, brain.modelId)
                LlmEndpointCatalog.GROQ_ID -> list += AudioProvider.Groq(brain.apiKey)
                LlmEndpointCatalog.OPENAI_ID -> list += AudioProvider.OpenAi(brain.apiKey)
            }
        }
        val store = ProviderKeyStore(context)
        store.getKey(LlmEndpointCatalog.GEMINI_ID)?.takeIf { it.isNotBlank() }?.let { key ->
            val savedModel = store.getSelectedModel(LlmEndpointCatalog.GEMINI_ID)
                ?.takeIf { it.isNotBlank() } ?: GEMINI_DEFAULT_AUDIO_MODEL
            if (list.none { it is AudioProvider.Gemini }) list += AudioProvider.Gemini(key, savedModel)
        }
        store.getKey(LlmEndpointCatalog.GROQ_ID)?.takeIf { it.isNotBlank() }?.let { key ->
            if (list.none { it is AudioProvider.Groq }) list += AudioProvider.Groq(key)
        }
        store.getKey(LlmEndpointCatalog.OPENAI_ID)?.takeIf { it.isNotBlank() }?.let { key ->
            if (list.none { it is AudioProvider.OpenAi }) list += AudioProvider.OpenAi(key)
        }
        list
    }.getOrDefault(emptyList())

    private fun resolveProvider(context: Context): AudioProvider? =
        orderedProviders(context).firstOrNull()

    /** Checks whether raw 16 kHz mono PCM contains audible vocal energy above ambient floor. */
    internal fun hasAudibleSpeechEnergy(pcm16Le: ByteArray): Boolean {
        val rms = MicStream.level(pcm16Le, pcm16Le.size)
        return rms >= MIN_SPEECH_RMS
    }

    private fun hasNetwork(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (android.os.Build.FINGERPRINT == "robolectric") return true
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    /**
     * Reads ONLY saved contact display names (never phone numbers) as optional STT vocabulary hints
     * so Indian/Tamil names like "Monisha", "Hari", "Amma" are transcribed accurately instead of
     * being distorted into unrelated words.
     */
    fun safeContactNameHints(context: Context): List<String> {
        val now = System.currentTimeMillis()
        if (cachedHints.isNotEmpty() && now - cachedHintsAtMs < HINT_CACHE_TTL_MS) {
            return cachedHints
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val names = LinkedHashSet<String>()
        runCatching {
            val proj = arrayOf(ContactsContract.Contacts.DISPLAY_NAME)
            context.contentResolver.query(ContactsContract.Contacts.CONTENT_URI, proj, null, null, null)
                ?.use { cursor ->
                    while (cursor.moveToNext() && names.size < MAX_CONTACT_HINTS) {
                        val name = cursor.getString(0).orEmpty().trim()
                        if (name.length in 2..36 && !name.all { it.isDigit() || it == '+' || it == ' ' }) {
                            names.add(name)
                        }
                    }
                }
        }
        return names.toList().also {
            cachedHints = it
            cachedHintsAtMs = now
        }
    }

    /** Wrap mono 16-bit little-endian PCM bytes in a standard 44-byte RIFF/WAVE header. */
    fun pcm16ToWav(pcm16Le: ByteArray, sampleRate: Int = MicStream.RATE): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcm16Le.size
        val chunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(chunkSize)
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16) // PCM subchunk size
            putShort(1.toShort()) // AudioFormat = PCM (1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataSize)
        }
        out.write(header.array())
        out.write(pcm16Le)
        return out.toByteArray()
    }

    /**
     * Transcribes one captured utterance ([pcm16]) accurately across spoken Tamil (`பேச்சு வழக்கு`),
     * English, and Tanglish using the active configured provider. Returns null on network/API failure
     * so callers can seamlessly fall back to offline `SpeechRecognizer` / Moonshine.
     */
    suspend fun transcribeSpeech(
        context: Context,
        pcm16: ByteArray,
        contactHints: List<String> = emptyList(),
    ): String? = withContext(Dispatchers.IO) {
        if (pcm16.size < MicStream.RATE / 4) return@withContext null
        val durationMs = (pcm16.size.toLong() * 1000L) / (MicStream.RATE * 2L)
        if (!hasAudibleSpeechEnergy(pcm16)) {
            ZaraDiagnosticTracer.noteAudioCapture("vad_low_energy_skip", durationMs)
            return@withContext null
        }
        val providers = orderedProviders(context)
        if (providers.isEmpty() || !hasNetwork(context)) return@withContext null

        val wavBytes = pcm16ToWav(pcm16, MicStream.RATE)
        val prefersTamil = ZaraConfigStore.prefersTamil(context)
        val whisperLanguage = if (!prefersTamil) "en" else null
        val allHints = (
            listOf(
                "Zara", "Mohanraj", "Mohan", "Amma", "WhatsApp", "YouTube", "Bluetooth", "Settings",
                "ChatGPT", "Chrome", "Anirudh", "AR Rahman", "Vadivelu", "video", "comedy", "song",
                "play", "open", "search", "continue", "previous", "pannu", "panni", "podu", "athaye",
            ) + contactHints
            ).distinct().take(85)
        val hintsLine = allHints.joinToString(", ")

        val started = System.currentTimeMillis()
        for (provider in providers) {
            if (isCooledDown(provider)) continue
            val raw = when (provider) {
            is AudioProvider.Gemini -> {
                val prompt = buildString {
                    appendLine("Transcribe this audio word-for-word accurately as spoken.")
                    appendLine("The speaker naturally uses spoken colloquial Tamil (பேச்சு வழக்கு), Tanglish (Tamil in English script), English, or natural Tamil-English code-mixing.")
                    appendLine("CRITICAL TRANSCRIPTION RULES:")
                    appendLine("1. ALWAYS keep person/contact names, song titles, artists, app names, numbers, and English tech words in exact ENGLISH / LATIN script (e.g., 'Anirudh songs', 'Leo', 'Mohan-ku call pannu', 'YouTube open panni Anirudh songs search pannu', 'First settings open pannu, athukku apram Bluetooth off pannu').")
                    appendLine("2. NEVER translate or rewrite Tanglish into formal/literary book Tamil, and NEVER modify song titles or proper names.")
                    appendLine("3. NEVER transliterate English or Indian person names into Tamil script ('Priya', 'Karthik', 'Dinesh', 'Bala', 'Hari', 'Mohan', 'Amma' in Latin script).")
                    appendLine("4. Preserve multi-clause sentence boundaries cleanly (commas / periods) and write spoken numbers as digits (e.g., '9876543210').")
                    appendLine("5. Keep genuine Tamil words in spoken Tamil or faithful Tanglish without changing meaning.")
                    appendLine("Saved contacts & app names to prefer in English spelling: $hintsLine")
                    append("If the audio contains only background noise or no clear human speech, return empty text.")
                }
                callGeminiAudio(provider.apiKey, provider.modelId, wavBytes, prompt, maxTokens = 380)
            }
            is AudioProvider.Groq -> {
                val hintPrompt = "Colloquial Tamil, Tanglish & English speech. Preserve contact names, song titles, numbers & apps in English script without literary Tamil translation: ${hintsLine.take(460)}"
                callWhisperMultipart(
                    url = "https://api.groq.com/openai/v1/audio/transcriptions",
                    apiKey = provider.apiKey,
                    modelId = "whisper-large-v3-turbo",
                    wavBytes = wavBytes,
                    hintPrompt = hintPrompt,
                    language = whisperLanguage,
                )
            }
            is AudioProvider.OpenAi -> {
                val hintPrompt = "Colloquial Tamil, Tanglish & English speech. Preserve contact names, song titles, numbers & apps in English script without literary Tamil translation: ${hintsLine.take(460)}"
                callWhisperMultipart(
                    url = "https://api.openai.com/v1/audio/transcriptions",
                    apiKey = provider.apiKey,
                    modelId = "whisper-1",
                    wavBytes = wavBytes,
                    hintPrompt = hintPrompt,
                    language = whisperLanguage,
                )
            }
            }
            val cleaned = sanitizeSttOutput(raw, durationMs)
            if (cleaned != null) {
                ZaraDiagnosticTracer.noteAudioCapture(
                    status = "cloud_stt_ok:${provider::class.simpleName}",
                    durationMs = durationMs,
                    sttLatencyMs = System.currentTimeMillis() - started,
                )
                return@withContext cleaned
            }
        }
        ZaraDiagnosticTracer.noteAudioCapture(
            status = "cloud_stt_empty_or_failed",
            durationMs = durationMs,
            sttLatencyMs = System.currentTimeMillis() - started,
        )
        null
    }

    internal fun sanitizeSttOutput(raw: String?, durationMs: Long): String? {
        val text = raw?.trim()
            ?.replace(Regex("(?i)\\[(?:inaudible|silence|music|noise)\\]|\\((?:inaudible|silence|music|noise)\\)"), " ")
            ?.replace(Regex("[\\u0900-\\u0B7F\\u0C00-\\u0D7F]+"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val norm = text.lowercase(Locale.ROOT).trimEnd('.', '!', '?')
        if (norm in setOf("(inaudible)", "(silence)", "inaudible", "silence", "no speech")) return null
        if (durationMs < 1_800L && norm in SILENCE_HALLUCINATIONS) {
            return null
        }
        return text
    }

    /**
     * Checks a short VAD-gated standby clip strictly for **"Hey Zara"** (or Tamil `ஹே ஜாரா`),
     * optionally returning any trailing command spoken in the same breath.
     */
    suspend fun checkHeyZaraWake(
        context: Context,
        pcm16: ByteArray,
    ): StandbyWakeListener.WakeMatch? = withContext(Dispatchers.IO) {
        if (pcm16.size < MicStream.RATE / 3) return@withContext null
        val providers = orderedProviders(context).filter { !isCooledDown(it) }
        if (providers.isEmpty() || !hasNetwork(context)) return@withContext null

        val wavBytes = pcm16ToWav(pcm16, MicStream.RATE)
        for (provider in providers) {
            val match = when (provider) {
            is AudioProvider.Gemini -> {
                val wakeModel = if (provider.modelId.contains("pro", ignoreCase = true)) {
                    GEMINI_DEFAULT_AUDIO_MODEL
                } else {
                    provider.modelId
                }
                val prompt = """
                    Listen carefully to this short voice clip.
                    Does the speaker start with the wake phrase "Hey Zara" (English "Hey Zara" or Tamil "ஹே ஜாரா" / "ஏய் ஜாரா")?
                    STRICT RULE: Reject bare "Zara", "Okay Zara", "Hi Zara", "Hey AURA", and unrelated speech.
                    If YES, reply ONLY with: HEY_ZARA|<trailing command if spoken after Hey Zara, otherwise empty>
                    Examples:
                    - User says "Hey Zara" -> HEY_ZARA|
                    - User says "Hey Zara Amma ku call pannu" -> HEY_ZARA|Amma ku call pannu
                    If NO or unclear noise -> reply ONLY with: NO
                """.trimIndent()
                val raw = callGeminiAudio(provider.apiKey, wakeModel, wavBytes, prompt, maxTokens = 96)
                raw?.let(::parseHeyZaraResponse)
            }
            is AudioProvider.Groq, is AudioProvider.OpenAi -> {
                val transcript = when (provider) {
                    is AudioProvider.Groq -> callWhisperMultipart(
                        url = "https://api.groq.com/openai/v1/audio/transcriptions",
                        apiKey = provider.apiKey,
                        modelId = "whisper-large-v3-turbo",
                        wavBytes = wavBytes,
                        hintPrompt = "Hey Zara. ஹே ஜாரா.",
                    )
                    is AudioProvider.OpenAi -> callWhisperMultipart(
                        url = "https://api.openai.com/v1/audio/transcriptions",
                        apiKey = provider.apiKey,
                        modelId = "whisper-1",
                        wavBytes = wavBytes,
                        hintPrompt = "Hey Zara. ஹே ஜாரா.",
                    )
                    else -> null
                }
                transcript?.let(StandbyWakeListener::extractWakeCommand)
            }
            }
            if (match != null) return@withContext match
        }
        null
    }

    /** Pure JVM parser for Gemini's strict `HEY_ZARA|...` wake verification format. */
    internal fun parseHeyZaraResponse(raw: String): StandbyWakeListener.WakeMatch? {
        val clean = raw.trim().trim('`', '"', '\'').trim()
        if (clean.isEmpty() || clean.equals("NO", ignoreCase = true)) return null
        if (clean.startsWith("HEY_ZARA", ignoreCase = true)) {
            val pipeIdx = clean.indexOf('|')
            val trailing = if (pipeIdx >= 0) {
                clean.substring(pipeIdx + 1).trim().takeIf { it.isNotEmpty() }
            } else {
                clean.removeRange(0, "HEY_ZARA".length).trim(' ', ':', '-', ',').takeIf { it.isNotEmpty() }
            }
            return StandbyWakeListener.WakeMatch(trailingCommand = trailing)
        }
        return StandbyWakeListener.extractWakeCommand(clean)
    }

    private suspend fun callGeminiAudio(
        apiKey: String,
        modelId: String,
        wavBytes: ByteArray,
        prompt: String,
        maxTokens: Int,
    ): String? {
        val cleanModel = modelId.removePrefix("models/").trim().ifEmpty { GEMINI_DEFAULT_AUDIO_MODEL }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent"
        val audioB64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

        fun buildPayload(includeThinking: Boolean): String {
            val genConfig = JSONObject().apply {
                put("temperature", 0.0)
                put("maxOutputTokens", maxTokens)
                if (includeThinking) {
                    val thinking = if (GeminiThinkingWire.usesThinkingLevel(cleanModel)) {
                        JSONObject().put("thinkingLevel", "LOW")
                    } else {
                        JSONObject().put("thinkingBudget", 0)
                    }
                    put("thinkingConfig", thinking)
                }
            }
            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "audio/wav")
                            .put("data", audioB64),
                    ),
                )
            return JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", genConfig)
                .toString()
        }

        val firstAttempt = executeGeminiPost(url, apiKey, buildPayload(includeThinking = true))
        val rawText = if (firstAttempt.httpCode == 400) {
            Log.w(TAG, "Gemini audio HTTP 400 with thinkingConfig on $cleanModel; retrying cleanly")
            executeGeminiPost(url, apiKey, buildPayload(includeThinking = false)).text
        } else {
            firstAttempt.text
        }
        return rawText?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("(empty)", ignoreCase = true)
        }
    }

    private data class HttpTextResult(val httpCode: Int, val text: String?)

    private fun noteHttpErrorByUrl(url: String, httpCode: Int) {
        val key = when {
            url.contains("generativelanguage.googleapis.com") -> "gemini"
            url.contains("api.groq.com") -> "groq"
            url.contains("api.openai.com") -> "openai"
            else -> return
        }
        val cooldown = when {
            httpCode == 401 || httpCode == 403 -> COOLDOWN_AUTH_MS
            httpCode == 429 || httpCode >= 500 -> COOLDOWN_RATE_LIMIT_MS
            else -> 0L
        }
        if (cooldown > 0L) {
            providerCooldownUntil[key] = System.currentTimeMillis() + cooldown
        }
    }

    private suspend fun executeGeminiPost(url: String, apiKey: String, payloadJson: String): HttpTextResult {
        val started = System.currentTimeMillis()
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(payloadJson.toRequestBody(JSON_MEDIA))
            .build()
        val call = client.newCall(req)
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    noteHttpErrorByUrl(url, resp.code)
                    val err = runCatching { resp.body?.string().orEmpty() }.getOrDefault("").take(200)
                    Log.w(TAG, "Gemini audio HTTP ${resp.code}: $err")
                    return@use HttpTextResult(resp.code, null)
                }
                val bodyStr = resp.body?.string().orEmpty()
                val text = parseGeminiTextResponse(bodyStr)
                Log.d(TAG, "Gemini audio transcribed (${text?.length ?: 0} chars) in ${System.currentTimeMillis() - started}ms")
                HttpTextResult(resp.code, text)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (err: Exception) {
            Log.w(TAG, "Gemini audio call failed: ${err.message}")
            HttpTextResult(0, null)
        } finally {
            cancelHook?.dispose()
        }
    }

    private fun parseGeminiTextResponse(jsonStr: String): String? = runCatching {
        val root = JSONObject(jsonStr)
        val candidates = root.optJSONArray("candidates") ?: return null
        val parts = candidates.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            val t = part.optString("text", "")
            if (t.isNotBlank()) sb.append(t)
        }
        sb.toString().trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private suspend fun callWhisperMultipart(
        url: String,
        apiKey: String,
        modelId: String,
        wavBytes: ByteArray,
        hintPrompt: String,
        language: String? = null,
    ): String? {
        val started = System.currentTimeMillis()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wavBytes.toRequestBody(WAV_MEDIA))
            .addFormDataPart("model", modelId)
            .addFormDataPart("prompt", hintPrompt)
            .addFormDataPart("response_format", "json")
            .apply {
                if (!language.isNullOrBlank()) addFormDataPart("language", language)
            }
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        val call = client.newCall(req)
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    noteHttpErrorByUrl(url, resp.code)
                    val err = runCatching { resp.body?.string().orEmpty() }.getOrDefault("").take(200)
                    Log.w(TAG, "Whisper HTTP ${resp.code}: $err")
                    return@use null
                }
                val text = JSONObject(resp.body?.string().orEmpty())
                    .optString("text", "")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                Log.d(TAG, "Whisper transcribed (${text?.length ?: 0} chars) in ${System.currentTimeMillis() - started}ms")
                text
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (err: Exception) {
            Log.w(TAG, "Whisper call failed: ${err.message}")
            null
        } finally {
            cancelHook?.dispose()
        }
    }
}
