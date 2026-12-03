package com.aura.aura_ui.voice.local

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.aura.aura_ui.agent.voice.vad.SegmenterConfig
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.AuraTTSManager
import com.aura.aura_ui.voice.CommAudio
import com.aura.aura_ui.voice.LocalVoices
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.MoonshineStt
import com.aura.aura_ui.voice.PiperSpeaker
import com.aura.aura_ui.voice.VoiceIo
import com.aura.aura_ui.zara.AudioTranscriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * On-phone ears and mouth ([VoiceIo]):
 * - When Moonshine offline English is active: Silero VAD + `MicStream(VOICE_COMMUNICATION)` + Moonshine + Piper.
 * - When Tamil/Tanglish/English + configured Gemini/Groq/OpenAI key & network are active:
 *   silent `MicStream(VOICE_RECOGNITION)` + Silero VAD + [AudioTranscriber] (zero system mic chimes,
 *   full colloquial `பேச்சு வழக்கு` Tamil/Tanglish & saved contact name accuracy).
 * - Otherwise offline fallback: Android [RecognizerEars] with 5-best contact hypothesis matching.
 */
class LocalVoice(
    private val context: Context,
    private val scope: CoroutineScope,
    private val listener: VoiceIo.Listener,
) : VoiceIo {

    private val voice = LocalVoices.byId(
        context.getSharedPreferences("aura_voice_settings", Context.MODE_PRIVATE).getString("selected_voice_id", null),
    )
    private val systemTts by lazy { AuraTTSManager(context.applicationContext) }
    private val prefersTamil = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(context)
    private val useMoonshine = !prefersTamil && MoonshineStt.isAvailable(context)
    private val mic = MicStream(context, scope, ::onMic)
    private val cloudMic = MicStream(
        context = context,
        scope = scope,
        onChunk = ::onMic,
        segmenterConfig = SegmenterConfig(
            startThreshold = 0.36f,
            endThreshold = 0.24f,
            minSpeechMs = 64,
            silenceEndMs = 1_500,
        ),
        audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
    )
    private var recognizer: RecognizerEars? = null
    private var activeCloudVad = false
    private var cloudSettleJob: Job? = null
    private var activeSttJob: Job? = null
    private val bargeInGate = com.aura.aura_ui.voice.BargeInGate()
    private val listenGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val speakingGen = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activePiperToken: Long = 0L
    @Volatile private var cachedHints: List<String> = emptyList()
    @Volatile private var consecutiveCloudMisses = 0

    @Volatile override var listening = false
        private set
    override val supportsBargeIn: Boolean get() = useMoonshine
    @Volatile override var speaking = false
        private set
    @Volatile private var speakingSinceMs = 0L
    @Volatile private var lastSpokenEndedAtMs = 0L
    @Volatile private var closed = false

    private val preRoll = ArrayDeque<ByteArray>()
    private val utterance = ByteArrayOutputStream()
    private val streamText = StringBuilder()
    @Volatile private var streamStarted = false
    @Volatile private var inSpeech = false
    @Volatile private var utteranceMs = 0

    override suspend fun open(): Boolean {
        if (useMoonshine) scope.launch(Dispatchers.Default) { runCatching { MoonshineStt.preload(context) } }
        scope.launch(Dispatchers.IO) { cachedHints = AudioTranscriber.safeContactNameHints(context) }
        if (PiperSpeaker.isAvailable(context, voice)) {
            PiperSpeaker.preload(context, voice)
        } else {
            // Pre-warm Android TTS engine so first utterance never drops on init race.
            systemTts
        }
        if (!useMoonshine && !AudioTranscriber.isAvailable(context) && !SpeechRecognizer.isRecognitionAvailable(context)) {
            listener.onTrouble("Download the on-device speech model or add an AI API key in Settings to talk to Zara AI.")
            return false
        }
        return true
    }

    override fun listen(on: Boolean) {
        if (closed || on == listening) return
        listening = on
        listenGen.incrementAndGet()
        activeSttJob?.cancel()
        activeSttJob = null
        bargeInGate.reset()
        cloudSettleJob?.cancel()
        cloudSettleJob = null

        if (useMoonshine) {
            if (on) {
                CommAudio.enter(context)
                if (!mic.start()) {
                    listening = false
                    listener.onTrouble("Microphone permission or audio capture is unavailable.")
                }
            } else {
                mic.stop()
                clearUtteranceBuffers()
            }
            return
        }

        if (!on) {
            activeCloudVad = false
            cloudMic.stop()
            recognizer?.stop()
            recognizer = null
            clearUtteranceBuffers()
            return
        }

        stopSpeaking() // Pause cleanly so Zara doesn't hear her own TTS tail
        if (AudioTranscriber.isAvailable(context)) {
            recognizer?.stop()
            recognizer = null
            startCloudVadTurn()
        } else {
            activeCloudVad = false
            cloudMic.stop()
            startRecognizerEars()
        }
    }

    private fun startCloudVadTurn() {
        activeCloudVad = true
        clearUtteranceBuffers()
        scope.launch(Dispatchers.IO) {
            if (cachedHints.isEmpty()) cachedHints = AudioTranscriber.safeContactNameHints(context)
        }
        cloudSettleJob = scope.launch {
            val sinceSpoken = System.currentTimeMillis() - lastSpokenEndedAtMs
            if (sinceSpoken in 0L until CLOUD_TAIL_SETTLE_MS) {
                delay(CLOUD_TAIL_SETTLE_MS - sinceSpoken)
            }
            var attempt = 0
            while (!closed && listening && activeCloudVad && attempt < 5) {
                if (cloudMic.start() && cloudMic.running) return@launch
                attempt++
                delay(180L)
            }
            if (!cloudMic.running && !closed && listening) {
                activeCloudVad = false
                if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    Log.w(TAG, "cloudMic could not start after retries — falling back to RecognizerEars")
                    startRecognizerEars()
                } else {
                    listening = false
                    listener.onTrouble("Microphone permission or audio capture is unavailable.")
                }
            }
        }
    }

    private fun startRecognizerEars() {
        recognizer?.stop()
        recognizer = RecognizerEars(
            context = context,
            listener = listener,
            shouldContinue = { listening && !speaking && !closed },
            lastSpokenEndedAtMs = { lastSpokenEndedAtMs },
            hintsProvider = { cachedHints },
            onFatalError = { listening = false },
        ).also { it.start() }
    }

    private fun clearUtteranceBuffers() {
        synchronized(utterance) {
            utterance.reset()
            preRoll.clear()
        }
        inSpeech = false
        utteranceMs = 0
        listener.onLevel(0f)
    }

    private fun onMic(pcm: ByteArray, events: List<SpeechEvent>, level: Float) {
        if (!speaking) listener.onLevel(level)
        if (speaking && useMoonshine) {
            val vadActive = inSpeech || events.any { it is SpeechEvent.SpeechStart }
            val decision = bargeInGate.evaluate(
                nowMs = System.currentTimeMillis(),
                isSpeaking = true,
                sayStartedAtMs = speakingSinceMs,
                playbackStartedAtMs = speakingSinceMs,
                vadSpeechActive = vadActive,
                micRms = level,
                recentSpeakerRms = 0.05f,
            )
            if (!decision.confirmed) {
                if (events.any { it is SpeechEvent.SpeechStart }) {
                    listener.onBargeInEvaluated(false, decision.reason)
                }
            } else {
                listener.onBargeInEvaluated(true, decision.reason)
                stopSpeakingInternal("confirmed_barge_in")
                listener.onUserSpeech(true)
            }
        }
        var ended = false
        synchronized(utterance) {
            for (e in events) when (e) {
                SpeechEvent.SpeechStart -> {
                    inSpeech = true
                    utteranceMs = 0
                    utterance.reset()
                    preRoll.forEach { utterance.write(it) }
                    preRoll.clear()
                    if (!speaking) listener.onUserSpeech(true)
                }
                SpeechEvent.SpeechEnd -> ended = true
            }
            if (inSpeech) {
                utterance.write(pcm)
                utteranceMs += MicStream.CHUNK_MS
                if (utteranceMs >= MAX_UTTERANCE_MS) ended = true
            } else {
                preRoll.addLast(pcm)
                while (preRoll.size > PRE_ROLL_MS / MicStream.CHUNK_MS) preRoll.removeFirst()
            }
        }
        if (ended && inSpeech) finishUtterance()
    }

    private fun finishUtterance() {
        val capturedGen = listenGen.get()
        val audio = synchronized(utterance) {
            inSpeech = false
            utterance.toByteArray().also { utterance.reset() }
        }
        if (!speaking) listener.onUserSpeech(false)
        if (!listening || speaking) return
        if (audio.size < MicStream.RATE * 2 * MIN_UTTERANCE_MS / 1000) return
        listener.onHearing("…")
        val wasCloudVad = activeCloudVad
        activeSttJob?.cancel()
        activeSttJob = scope.launch(Dispatchers.Default) {
            if (wasCloudVad) {
                val hints = cachedHints.ifEmpty {
                    AudioTranscriber.safeContactNameHints(context).also { cachedHints = it }
                }
                val text = runCatching { AudioTranscriber.transcribeSpeech(context, audio, hints) }
                    .onFailure {
                        if (it !is CancellationException) Log.w(TAG, "cloud audio STT failed: ${it.message}")
                    }
                    .getOrNull()?.trim().orEmpty()
                if (capturedGen != listenGen.get() || speaking || closed || !listening) return@launch
                listener.onHearing("")
                if (text.isNotEmpty()) {
                    consecutiveCloudMisses = 0
                    listener.onHeard(text)
                } else {
                    val spokeSubstantially = audio.size >= MicStream.RATE * 2 && AudioTranscriber.hasAudibleSpeechEnergy(audio)
                    if (spokeSubstantially) consecutiveCloudMisses++
                    val shouldFallbackOffline = (!AudioTranscriber.isAvailable(context) || consecutiveCloudMisses >= 2) &&
                        SpeechRecognizer.isRecognitionAvailable(context)
                    if (shouldFallbackOffline) {
                        Log.w(TAG, "Switching to RecognizerEars fallback (misses=$consecutiveCloudMisses)")
                        consecutiveCloudMisses = 0
                        activeCloudVad = false
                        cloudMic.stop()
                        startRecognizerEars()
                    }
                }
            } else {
                val text = runCatching { MoonshineStt.transcribe(context, audio) }
                    .onFailure {
                        if (it !is CancellationException) Log.w(TAG, "transcription failed: ${it.message}")
                    }
                    .getOrNull()?.trim().orEmpty()
                if (capturedGen != listenGen.get() || closed || !listening || speaking) {
                    return@launch
                }
                listener.onHearing("")
                if (text.isNotEmpty()) {
                    listener.onHeard(text)
                }
            }
        }
    }

    override fun say(text: String) {
        if (closed || text.isBlank()) return
        stopSpeakingInternal("superseded_by_new_reply")
        val spGen = speakingGen.incrementAndGet()
        bargeInGate.reset()
        speaking = true
        speakingSinceMs = System.currentTimeMillis()
        val done = { completed: Boolean, reason: String ->
            if (speaking && spGen == speakingGen.get()) {
                speaking = false
                if (completed) lastSpokenEndedAtMs = System.currentTimeMillis()
                listener.onLevel(0f)
                listener.onSpokenWithReason(completed, reason)
            }
        }
        val containsTamilScript = text.any { it in '\u0B80'..'\u0BFF' }
        val useEnglishPiper = !prefersTamil && !containsTamilScript && !com.aura.aura_ui.zara.ZaraLanguagePolicy.shouldUseTamilTts(text, prefersTamil)
        if (useMoonshine) CommAudio.enter(context)
        val piper = if (useEnglishPiper && PiperSpeaker.isAvailable(context, voice)) {
            val piperTok = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.PIPER) {
                stopSpeakingInternal("preempted_by_arbiter")
            }
            activePiperToken = piperTok
            val started = PiperSpeaker.speak(
                context = context,
                text = text,
                voice = voice,
                voiceChat = useMoonshine,
                onFinished = { completed ->
                    if (activePiperToken == piperTok) activePiperToken = 0L
                    com.aura.aura_ui.zara.ZaraVoiceArbiter.release(piperTok, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.PIPER)
                    done(completed, if (completed) "piper_completed" else "piper_interrupted_or_failed")
                },
            )
            if (!started) {
                if (activePiperToken == piperTok) activePiperToken = 0L
                com.aura.aura_ui.zara.ZaraVoiceArbiter.release(piperTok, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.PIPER)
            }
            started
        } else {
            false
        }
        if (!piper) {
            listener.onSpeaking(text)
            systemTts.speakWithStatus(text, voice.id) { ok ->
                done(ok, if (ok) "tts_natural_completion" else "tts_error_or_unexpected_stop")
            }
        }
    }

    override fun sayChunk(text: String, flush: Boolean) {
        if (closed || text.isBlank()) return
        if (flush) {
            stopSpeakingInternal("superseded_by_stream_reply")
            speakingGen.incrementAndGet()
            bargeInGate.reset()
            speaking = true
            speakingSinceMs = System.currentTimeMillis()
            streamStarted = true
            synchronized(streamText) { streamText.setLength(0) }
            if (useMoonshine) CommAudio.enter(context)
        } else if (!speaking) {
            return
        }
        listener.onSpeakingProgress()
        val combined = synchronized(streamText) {
            if (streamText.isNotEmpty()) streamText.append(' ')
            streamText.append(text.trim())
            streamText.toString()
        }
        listener.onSpeaking(combined)
        systemTts.speakChunk(text, voice.id, flush = flush)
    }

    override fun finishSayStream() {
        if (closed) return
        val spGen = speakingGen.get()
        if (!streamStarted) {
            speaking = false
            listener.onLevel(0f)
            listener.onSpokenWithReason(true, "empty_stream_finish")
            return
        }
        streamStarted = false
        listener.onSpeakingProgress()
        systemTts.finishChunkStreamWithStatus { ok ->
            if (speaking && spGen == speakingGen.get()) {
                speaking = false
                lastSpokenEndedAtMs = System.currentTimeMillis()
                listener.onLevel(0f)
                listener.onSpokenWithReason(ok, if (ok) "tts_stream_natural_completion" else "tts_stream_error_or_stop")
            }
        }
    }

    override fun stopSpeaking() = stopSpeakingInternal("explicit_stop_speaking")

    private fun stopSpeakingInternal(reason: String) {
        streamStarted = false
        bargeInGate.reset()
        val piperTok = activePiperToken
        activePiperToken = 0L
        if (piperTok != 0L) {
            com.aura.aura_ui.zara.ZaraVoiceArbiter.release(piperTok, com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.PIPER)
        }
        if (!speaking) return
        speakingGen.incrementAndGet()
        speaking = false
        lastSpokenEndedAtMs = System.currentTimeMillis()
        PiperSpeaker.stop()
        systemTts.stop()
        listener.onLevel(0f)
        listener.onSpokenWithReason(false, reason)
    }

    override fun close() {
        if (closed) return
        closed = true
        activeCloudVad = false
        activeSttJob?.cancel()
        activeSttJob = null
        cloudSettleJob?.cancel()
        cloudSettleJob = null
        listen(false)
        stopSpeaking()
        cloudMic.stop()
        mic.stop()
        recognizer?.stop()
        systemTts.release()
        CommAudio.leave(context)
    }

    private companion object {
        const val TAG = "LocalVoice"
        const val PRE_ROLL_MS = 640
        const val MIN_UTTERANCE_MS = 240
        const val MAX_UTTERANCE_MS = 35_000
        const val AEC_SETTLE_MS = 500L
        const val CLOUD_TAIL_SETTLE_MS = 280L
    }
}

/**
 * Android's speech recogniser as ears, for offline Tamil/Tanglish or phones without cloud STT / Moonshine.
 * Uses 5-best hypotheses with contact hint ranking and stays listening indefinitely without auto-standby.
 */
private class RecognizerEars(
    private val context: Context,
    private val listener: VoiceIo.Listener,
    private val shouldContinue: () -> Boolean,
    private val lastSpokenEndedAtMs: () -> Long,
    private val hintsProvider: () -> List<String>,
    private val onFatalError: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    @Volatile private var stopped = false
    private var retryCount = 0
    private var consecutiveNoMatch = 0
    private var latestPartial = ""
    private var heardSpeechInTurn = false
    private var partialFlushed = false
    private var partialFlushRunnable: Runnable? = null
    private var noiseWatchdogRunnable: Runnable? = null

    private fun clearTurnTimers() {
        partialFlushRunnable?.let { main.removeCallbacks(it) }
        noiseWatchdogRunnable?.let { main.removeCallbacks(it) }
        partialFlushRunnable = null
        noiseWatchdogRunnable = null
        partialFlushed = false
        latestPartial = ""
        heardSpeechInTurn = false
    }

    fun start() = main.post {
        if (stopped || !shouldContinue()) return@post
        // Wait cleanly past the phone speaker's acoustic tail after TTS playback ends so
        // Zara AI never hears her own greeting/reply echo and mistakes it for a command.
        val sinceSpoken = System.currentTimeMillis() - lastSpokenEndedAtMs()
        if (sinceSpoken in 0L until SPEAKER_TAIL_SETTLE_MS) {
            scheduleRestart(SPEAKER_TAIL_SETTLE_MS - sinceSpoken)
            return@post
        }
        clearTurnTimers()
        sr?.let { runCatching { it.cancel(); it.destroy() } }
        sr = null

        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull() ?: run {
            listener.onTrouble("Speech recognition isn't available on this phone.")
            onFatalError()
            return@post
        }
        sr = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                retryCount = 0
            }
            override fun onBeginningOfSpeech() {
                heardSpeechInTurn = true
                listener.onUserSpeech(true)
            }
            override fun onRmsChanged(rmsdB: Float) = listener.onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = listener.onUserSpeech(false)
            override fun onError(error: Int) {
                listener.onLevel(0f)
                clearTurnTimers()
                if (stopped) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    -> {
                        consecutiveNoMatch = 0
                        scheduleRestart(180L)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_AUDIO,
                    -> {
                        if (retryCount < 3) {
                            retryCount++
                            scheduleRestart(450L)
                        } else {
                            Log.w("RecognizerEars", "recogniser stopped after retries: error=$error")
                            listener.onTrouble("Speech recognition temporarily unavailable (error $error). Tap mic to try again.")
                            onFatalError()
                        }
                    }
                    else -> {
                        Log.w("RecognizerEars", "recogniser fatal error $error")
                        val trouble = if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            "Microphone permission is needed for voice input."
                        } else {
                            "Voice recognition interrupted (error $error)."
                        }
                        listener.onTrouble(trouble)
                        onFatalError()
                    }
                }
            }
            override fun onResults(results: Bundle?) {
                listener.onLevel(0f)
                clearTurnTimers()
                if (stopped) return
                val hypotheses = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
                    .orEmpty()
                val text = pickBestHypothesis(hypotheses, hintsProvider())
                if (!text.isNullOrBlank()) {
                    consecutiveNoMatch = 0
                    listener.onHeard(text)
                    // Backup re-arm in case downstream drops echo/1-char text without toggling listen().
                    if (shouldContinue()) scheduleRestart(350L)
                } else {
                    scheduleRestart(180L)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: return
                com.aura.aura_ui.zara.ZaraDiagnosticTracer.notePartialTranscript(p)
                listener.onHearing(p)
                if (p.length >= 2 && p != latestPartial) {
                    latestPartial = p
                    heardSpeechInTurn = true
                    consecutiveNoMatch = 0
                    noiseWatchdogRunnable?.let { main.removeCallbacks(it) }
                    partialFlushRunnable?.let { main.removeCallbacks(it) }
                    val flush = Runnable {
                        if (!stopped && !partialFlushed && latestPartial == p) {
                            partialFlushed = true
                            runCatching { r.stopListening() }
                        }
                    }
                    partialFlushRunnable = flush
                    main.postDelayed(flush, PARTIAL_STABLE_MS)
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val useTamilStt = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(context)
        val langTag = if (useTamilStt) "ta-IN" else "en-IN"
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 450L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_050L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                .putExtra(RecognizerIntent.EXTRA_MASK_OFFENSIVE_WORDS, false)
                .apply {
                    if (!useTamilStt) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                },
        )
    }

    private fun pickBestHypothesis(hypotheses: List<String>, contactHints: List<String>): String? {
        val top = hypotheses.firstOrNull() ?: return null
        if (hypotheses.size <= 1 || contactHints.isEmpty()) return top
        val normalizedHints = contactHints.asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 3 }
            .toList()
        if (normalizedHints.isEmpty()) return top
        val topLower = top.lowercase(Locale.ROOT)
        if (normalizedHints.any { hint -> topLower.contains(hint) }) return top
        for (alt in hypotheses.drop(1)) {
            val altLower = alt.lowercase(Locale.ROOT)
            if (normalizedHints.any { hint -> altLower.contains(hint) }) {
                Log.i("RecognizerEars", "Preferred n-best contact hypothesis '$alt' over '$top'")
                return alt
            }
        }
        return top
    }

    private fun scheduleRestart(delayMs: Long) {
        if (stopped || !shouldContinue()) return
        main.postDelayed({
            if (!stopped && shouldContinue()) start()
        }, delayMs)
    }

    fun stop() {
        stopped = true
        clearTurnTimers()
        main.removeCallbacksAndMessages(null)
        main.post {
            sr?.let { runCatching { it.cancel(); it.destroy() } }
            sr = null
        }
    }

    private companion object {
        const val SPEAKER_TAIL_SETTLE_MS = 320L
        const val PARTIAL_STABLE_MS = 2_200L
    }
}
