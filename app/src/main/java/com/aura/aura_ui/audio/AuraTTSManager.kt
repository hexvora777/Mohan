package com.aura.aura_ui.audio

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.aura.aura_ui.voice.PiperSpeaker
import com.aura.aura_ui.voice.LocalVoices
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The one place AURA speaks: the selected Piper voice (on-device neural) when downloaded, else Android TextToSpeech.
 *
 * - Contract: [speak] replaces anything playing; `onStart` fires when audio begins (or the utterance is
 *   skipped), `onComplete` when playback ends, never after [stop]. Both may run off the main thread.
 * - Fails: selected voice not downloaded → system TTS; system TTS not bound yet → utterance skipped, `onStart` and
 *   `onComplete` run.
 * - Change together: `voiceProfiles` with `LocalVoices.all` (same ids).
 */
class AuraTTSManager(context: Context) {

    private val appContext = context.applicationContext

    private val TAG = "AuraTTSManager"
    private var tts: TextToSpeech? = null
    @Volatile private var isReady = false
    private val callbackLock = Any()
    private val pendingCallbacks = ConcurrentHashMap<String, (Boolean) -> Unit>()
    @Volatile private var activeUtteranceId: String? = null
    @Volatile private var intentionalStopAtMs: Long = 0L
    @Volatile private var cachedTamilVoice: Voice? = null
    private val cachedVoiceById = ConcurrentHashMap<String, Voice>()
    @Volatile private var streamToken: Long = 0L
    @Volatile private var streamLockedTamil: Boolean = false
    private val streamSpoken = StringBuilder()

    // (locale, gender, index-within-gender) per edge-tts voice ID
    private data class VoiceProfile(val locale: Locale, val gender: String, val index: Int)

    private val voiceProfiles = mapOf(
        "en-US-AriaNeural"        to VoiceProfile(Locale.US,              "female", 0),
        "en-US-JennyNeural"       to VoiceProfile(Locale.US,              "female", 1),
        "en-US-GuyNeural"         to VoiceProfile(Locale.US,              "male",   0),
        "en-US-ChristopherNeural" to VoiceProfile(Locale.US,              "male",   1),
        "en-GB-SoniaNeural"       to VoiceProfile(Locale("en", "GB"),     "female", 0),
        "en-GB-RyanNeural"        to VoiceProfile(Locale("en", "GB"),     "male",   0),
    )

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                isReady = true
                cachedTamilVoice = null
                cachedVoiceById.clear()
                applyAudioRouting()
                if (com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(appContext)) {
                    applyTamilVoice()
                }
                Log.i(TAG, "TTS ready — ${tts?.voices?.size ?: 0} voices available")
            } else {
                Log.e(TAG, "TTS init failed: status=$status")
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("speaking")
            }
            override fun onDone(utteranceId: String) {
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("done")
                fireCallback(utteranceId, completed = true)
            }
            @Deprecated("Deprecated in API level 21")
            override fun onError(utteranceId: String) {
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("error")
                fireCallback(utteranceId, completed = false)
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("error:$errorCode")
                utteranceId?.let { fireCallback(it, completed = false) }
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                val id = utteranceId ?: return
                val isCurrent = synchronized(callbackLock) { id == activeUtteranceId }
                val intentional = (System.currentTimeMillis() - intentionalStopAtMs) <= 450L
                val status = when {
                    !isCurrent -> "stale_stopped"
                    intentional -> "stopped_by_caller"
                    interrupted -> "unexpected_interrupted"
                    else -> "stopped"
                }
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus(status)
                if (isCurrent) {
                    if (interrupted && !intentional) {
                        Log.w(TAG, "Unexpected TTS stop on active utterance ($id)")
                    }
                    fireCallback(id, completed = false)
                } else {
                    synchronized(callbackLock) { pendingCallbacks.remove(id) }
                }
            }
        })
    }

    /**
     * Speak [text] using the voice matching [voiceId]. [cache] keeps the neural audio on disk for
     * replay — only for a small fixed set of phrases (see `PiperSpeaker.speak`).
     */
    fun speak(
        text: String,
        voiceId: String,
        cache: Boolean = false,
        onStart: () -> Unit = {},
        onComplete: (() -> Unit)? = null,
    ) = speakWithStatus(text, voiceId, cache, onStart) { _ -> onComplete?.invoke() }

    /**
     * Speak [text] and report whether playback completed naturally (`true`) or was stopped/errored (`false`).
     */
    fun speakWithStatus(
        text: String,
        voiceId: String,
        cache: Boolean = false,
        onStart: () -> Unit = {},
        onCompleteStatus: ((completed: Boolean) -> Unit)? = null,
    ) {
        val prefersTamilConfig = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(appContext)
        val preferTamilLocale = com.aura.aura_ui.zara.ZaraLanguagePolicy.shouldUseTamilTts(text, prefersTamilConfig)
        // Guard: if any LLM accidentally outputs Telugu/Malayalam/Kannada/Devanagari scripts
        // when speaking in Tamil mode, replace with safe Tamil so TTS never speaks another language.
        val safeText = if ((preferTamilLocale || com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(appContext)) && containsForeignIndicScript(text)) {
            Log.w(TAG, "Blocked non-Tamil Indic script from TTS playback")
            "மன்னிக்கவும், தமிழில் மீண்டும் சொல்லுகிறேன்."
        } else {
            text
        }
        val token = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(
            com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS,
        ) {
            preemptPlayback()
        }

        intentionalStopAtMs = System.currentTimeMillis()
        preemptPendingCallbacks()
        PiperSpeaker.stop()
        tts?.stop()
        // PiperSpeaker ships English voices only — skip it when speaking Tamil/Tanglish so Android's
        // ta-IN TTS pronounces Tamil clearly.
        val voice = LocalVoices.byId(voiceId)
        if (!preferTamilLocale && PiperSpeaker.speak(
                context = appContext,
                text = safeText,
                voice = voice,
                cache = cache,
                onStart = onStart,
                onFinished = { completed ->
                    com.aura.aura_ui.zara.ZaraVoiceArbiter.release(token, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
                    onCompleteStatus?.invoke(completed)
                },
            )
        ) return
        // System TTS starts within a few ms of the request, so "started" is signalled up front.
        onStart()
        if (!isReady || tts == null) {
            Log.w(TAG, "TTS not ready, skipping utterance")
            com.aura.aura_ui.zara.ZaraVoiceArbiter.release(token, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
            onCompleteStatus?.invoke(false)
            return
        }
        // The status strip shows what Zara AI said.
        com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(safeText)
        if (preferTamilLocale) {
            applyTamilVoice()
        } else {
            applyVoice(voiceId)
        }
        val utteranceId = UUID.randomUUID().toString()
        synchronized(callbackLock) {
            activeUtteranceId = utteranceId
            pendingCallbacks[utteranceId] = { completed ->
                com.aura.aura_ui.zara.ZaraVoiceArbiter.release(token, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
                onCompleteStatus?.invoke(completed)
            }
        }
        val status = tts!!.speak(safeText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (status == TextToSpeech.ERROR) {
            Log.w(TAG, "TTS speak() returned ERROR; firing completion immediately")
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("speak_error")
            fireCallback(utteranceId, completed = false)
        }
    }

    /**
     * Queue a streamed sentence chunk onto Android TTS for instant first-sentence playback.
     * Locks the TTS voice once on [flush]=true so mixed Tamil-English streams NEVER switch voices
     * mid-sentence and flush active Android TTS playback.
     */
    fun speakChunk(
        text: String,
        voiceId: String,
        flush: Boolean,
        onStart: () -> Unit = {},
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val prefersTamilConfig = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(appContext)
        val hasTamilOrTanglish = com.aura.aura_ui.zara.ZaraLanguagePolicy.shouldUseTamilTts(trimmed, prefersTamilConfig)
        val safeText = if ((hasTamilOrTanglish || com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(appContext)) && containsForeignIndicScript(trimmed)) {
            Log.w(TAG, "Blocked non-Tamil Indic script from streamed TTS chunk")
            "மன்னிக்கவும்."
        } else {
            trimmed
        }
        if (flush) {
            intentionalStopAtMs = System.currentTimeMillis()
            preemptPendingCallbacks()
            streamToken = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(
                com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS,
            ) {
                preemptPlayback()
            }
            PiperSpeaker.stop()
            tts?.stop()
            // Lock voice at start of stream: in Tamil-primary mode keep ta-IN if ANY Tamil/Tanglish
            // is used so subsequent English-worded sentences stay smooth instead of resetting TTS.
            streamLockedTamil = hasTamilOrTanglish || shouldLockTamilForStream(prefersTamilConfig, trimmed)
            if (isReady && tts != null) {
                if (streamLockedTamil) applyTamilVoice() else applyVoice(voiceId)
            }
            synchronized(streamSpoken) { streamSpoken.setLength(0) }
            onStart()
        }
        val combined = synchronized(streamSpoken) {
            if (streamSpoken.isNotEmpty()) streamSpoken.append(' ')
            streamSpoken.append(safeText)
            streamSpoken.toString()
        }
        com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(combined)
        if (!isReady || tts == null) {
            Log.w(TAG, "TTS not ready, skipping streamed chunk")
            return
        }
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val chunkStatus = tts!!.speak(safeText, mode, null, "chunk-${UUID.randomUUID()}")
        if (chunkStatus == TextToSpeech.ERROR) {
            Log.w(TAG, "TTS speakChunk() returned ERROR")
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.noteTtsStatus("chunk_error")
        }
    }

    private fun shouldLockTamilForStream(prefersTamil: Boolean, sample: String): Boolean {
        if (!prefersTamil) return false
        // Only stay on English TTS when the first streamed chunk is clearly an all-English sentence (> 2 words)
        val asciiWords = sample.trim().split(Regex("\\s+")).filter { it.any { c -> c in 'A'..'Z' || c in 'a'..'z' } }
        return asciiWords.size < 3
    }

    /** Enqueue an end-of-stream marker so [onComplete] runs strictly after all queued chunks finish. */
    fun finishChunkStream(onComplete: () -> Unit) = finishChunkStreamWithStatus { _ -> onComplete() }

    fun finishChunkStreamWithStatus(onComplete: (completed: Boolean) -> Unit) {
        val tok = streamToken
        streamToken = 0L
        val releaseAndComplete: (Boolean) -> Unit = { completed ->
            if (tok != 0L) {
                com.aura.aura_ui.zara.ZaraVoiceArbiter.release(tok, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
            }
            onComplete(completed)
        }
        if (!isReady || tts == null) {
            releaseAndComplete(false)
            return
        }
        val markerId = "stream-end-${UUID.randomUUID()}"
        synchronized(callbackLock) {
            activeUtteranceId = markerId
            pendingCallbacks[markerId] = releaseAndComplete
        }
        val status = tts!!.playSilentUtterance(5L, TextToSpeech.QUEUE_ADD, markerId)
        if (status == TextToSpeech.ERROR) {
            fireCallback(markerId, completed = false)
        }
    }

    private fun containsForeignIndicScript(text: String): Boolean = text.any { ch ->
        // Devanagari (\u0900-\u097F), Bengali (\u0980-\u09FF), Gurmukhi (\u0A00-\u0A7F),
        // Gujarati (\u0A80-\u0AFF), Oriya (\u0B00-\u0B7F), Telugu (\u0C00-\u0C7F),
        // Kannada (\u0C80-\u0CFF), Malayalam (\u0D00-\u0D7F) — strictly exclude all non-Tamil Indic.
        (ch in '\u0900'..'\u0B7F') || (ch in '\u0C00'..'\u0D7F')
    }

    /** Configure audio attributes for phone-call playback (`USAGE_VOICE_COMMUNICATION`) vs standard media playback. */
    fun setCallAudioUsage(inCall: Boolean) {
        val usage = if (inCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        tts?.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }

    /**
     * Speak an adaptive multilingual AI call reply without foreign-script suppression, keeping
     * consistent voice gender aligned with [preferredVoiceId] across Tamil, Tanglish, English,
     * Hindi, Malayalam, Kannada, and Telugu.
     */
    fun speakCallAdaptive(
        text: String,
        languageLabel: String,
        preferredVoiceId: String,
        onStart: () -> Unit = {},
        onCompleteStatus: ((completed: Boolean) -> Unit)? = null,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onStart()
            onCompleteStatus?.invoke(true)
            return
        }
        val token = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(
            com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS,
        ) {
            preemptPlayback()
        }
        intentionalStopAtMs = System.currentTimeMillis()
        preemptPendingCallbacks()
        PiperSpeaker.stop()
        tts?.stop()

        onStart()
        if (!isReady || tts == null) {
            com.aura.aura_ui.zara.ZaraVoiceArbiter.release(token, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
            onCompleteStatus?.invoke(false)
            return
        }
        applyAdaptiveCallVoice(languageLabel, preferredVoiceId)
        val utteranceId = "call-${UUID.randomUUID()}"
        synchronized(callbackLock) {
            activeUtteranceId = utteranceId
            pendingCallbacks[utteranceId] = { completed ->
                com.aura.aura_ui.zara.ZaraVoiceArbiter.release(token, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
                onCompleteStatus?.invoke(completed)
            }
        }
        val status = tts!!.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (status == TextToSpeech.ERROR) {
            fireCallback(utteranceId, completed = false)
        }
    }

    private fun applyAdaptiveCallVoice(languageLabel: String, preferredVoiceId: String) {
        val langLower = languageLabel.lowercase(Locale.ROOT)
        val targetLocale = when {
            langLower.contains("tamil") || langLower.contains("tanglish") -> Locale("ta", "IN")
            langLower.contains("hindi") -> Locale("hi", "IN")
            langLower.contains("malayalam") -> Locale("ml", "IN")
            langLower.contains("kannada") -> Locale("kn", "IN")
            langLower.contains("telugu") -> Locale("te", "IN")
            else -> Locale("en", "IN")
        }
        val wantFemale = when (preferredVoiceId.trim().lowercase(Locale.ROOT)) {
            "charon", "fenrir", "orus", "enceladus", "algenib", "alnilam",
            "en-us-guyneural", "en-us-christopherneural", "en-gb-ryanneural",
            -> false
            else -> true
        }
        val allVoices = tts?.voices
        val pool = allVoices
            ?.filter { it.locale.language.equals(targetLocale.language, ignoreCase = true) }
            ?.sortedWith(
                compareByDescending<Voice> { it.locale.country.equals("IN", ignoreCase = true) }
                    .thenByDescending { !it.isNetworkConnectionRequired }
                    .thenByDescending { it.quality },
            )
            .orEmpty()
        val genderMatched = pool.filter { v ->
            val n = v.name.lowercase(Locale.ROOT)
            if (wantFemale) {
                n.contains("female") || n.contains("#f") || n.contains("-f-") || n.contains("-f")
            } else {
                (n.contains("male") && !n.contains("female")) || n.contains("#m") || n.contains("-m-") || n.contains("-m")
            }
        }
        val chosen = genderMatched.firstOrNull() ?: pool.firstOrNull()
        if (chosen != null) {
            tts?.voice = chosen
        } else {
            tts?.language = targetLocale
        }
    }

    /** Play as media: speaker output, media volume, full-band audio. Must match `PiperSpeaker`. */
    private fun applyAudioRouting() {
        tts?.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
    }

    private fun preemptPendingCallbacks() {
        val stale = synchronized(callbackLock) {
            activeUtteranceId = null
            pendingCallbacks.values.toList().also { pendingCallbacks.clear() }
        }
        stale.forEach { cb -> runCatching { cb(false) } }
    }

    private fun preemptPlayback() {
        intentionalStopAtMs = System.currentTimeMillis()
        streamToken = 0L
        synchronized(streamSpoken) { streamSpoken.setLength(0) }
        preemptPendingCallbacks()
        PiperSpeaker.stop()
        tts?.stop()
    }

    /** Stop any ongoing utterance and clear pending callbacks. */
    fun stop() {
        intentionalStopAtMs = System.currentTimeMillis()
        val tok = streamToken
        streamToken = 0L
        if (tok != 0L) {
            com.aura.aura_ui.zara.ZaraVoiceArbiter.release(tok, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.TTS)
        }
        synchronized(streamSpoken) { streamSpoken.setLength(0) }
        preemptPendingCallbacks()
        PiperSpeaker.stop()
        tts?.stop()
    }

    /** Release the TTS engine. Call when the owning component is destroyed. */
    fun release() {
        stop()
        tts?.shutdown()
        tts = null
        isReady = false
        cachedTamilVoice = null
        cachedVoiceById.clear()
    }

    // ─── Voice selection ──────────────────────────────────────────────────────

    private fun applyTamilVoice() {
        val cached = cachedTamilVoice
        if (cached != null) {
            tts?.voice = cached
            return
        }
        val taLocale = Locale("ta", "IN")
        runCatching { tts?.setLanguage(taLocale) }
        val allVoices = tts?.voices
        val chosen = allVoices
            ?.filter { v ->
                v.locale.language.equals("ta", ignoreCase = true)
            }
            ?.sortedWith(
                compareByDescending<Voice> { v -> v.locale.country.equals("IN", ignoreCase = true) }
                    .thenByDescending { v -> !v.isNetworkConnectionRequired }
                    .thenByDescending { v -> v.quality },
            )
            ?.firstOrNull()
        if (chosen != null) {
            cachedTamilVoice = chosen
            tts?.voice = chosen
            Log.d(TAG, "Tamil voice selected: ${chosen.name} (${chosen.locale}) quality=${chosen.quality}")
        } else {
            tts?.language = taLocale
            Log.d(TAG, "Tamil locale fallback: ta-IN")
        }
    }

    private fun applyVoice(voiceId: String) {
        val cached = cachedVoiceById[voiceId]
        if (cached != null) {
            tts?.voice = cached
            return
        }
        val profile = voiceProfiles[voiceId] ?: VoiceProfile(Locale.US, "female", 0)
        val allVoices = tts?.voices
        if (allVoices.isNullOrEmpty()) {
            tts?.language = profile.locale
            return
        }

        // Candidates: match locale, prefer offline, require at least QUALITY_HIGH
        val candidates = allVoices
            .filter { v ->
                v.locale.language == profile.locale.language &&
                v.locale.country  == profile.locale.country  &&
                !v.isNetworkConnectionRequired &&
                v.quality >= Voice.QUALITY_HIGH
            }
            .sortedByDescending { it.quality }

        // Try gender heuristic from voice name (not guaranteed by API but widespread)
        val genderMatches = candidates.filter { v ->
            val name = v.name.lowercase()
            if (profile.gender == "female")
                name.contains("female") || name.contains("#f") || name.contains("-f-")
            else
                (name.contains("male") && !name.contains("female")) ||
                name.contains("#m") || name.contains("-m-")
        }

        val pool = genderMatches.ifEmpty { candidates }
        val chosen = pool.getOrElse(profile.index) { pool.firstOrNull() }

        if (chosen != null) {
            cachedVoiceById[voiceId] = chosen
            tts?.voice = chosen
            Log.d(TAG, "Voice: ${chosen.name} quality=${chosen.quality} for $voiceId")
        } else {
            tts?.language = profile.locale
            Log.d(TAG, "Locale fallback: ${profile.locale} for $voiceId")
        }
    }

    private fun fireCallback(utteranceId: String, completed: Boolean) {
        val cb = synchronized(callbackLock) {
            if (activeUtteranceId == utteranceId) activeUtteranceId = null
            pendingCallbacks.remove(utteranceId)
        }
        cb?.invoke(completed)
    }
}
