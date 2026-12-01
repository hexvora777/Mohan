package com.aura.aura_ui.voice.local

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.AuraTTSManager
import com.aura.aura_ui.voice.CommAudio
import com.aura.aura_ui.voice.LocalVoices
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.MoonshineStt
import com.aura.aura_ui.voice.PiperSpeaker
import com.aura.aura_ui.voice.VoiceIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * On-phone ears and mouth ([VoiceIo]): Silero finds speech, Moonshine transcribes each utterance,
 * Piper speaks. Nothing leaves the phone.
 *
 * - Contract: an utterance is the audio from Silero's speech start (with [PRE_ROLL_MS] before it)
 *   to its end; it is transcribed once, so there are no partial transcripts. While Piper speaks the
 *   mic stays open on the echo-cancelled path, and the person talking over AURA cuts it off.
 * - Fails: without the Moonshine model, Android's own speech recogniser is used (offline when it
 *   can, no talking over AURA). Without a downloaded Piper voice, Android's text-to-speech speaks.
 * - Reads: `LocalVoiceModels` files; the voice chosen in Settings (`aura_voice_settings` /
 *   `selected_voice_id`).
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
    private var recognizer: RecognizerEars? = null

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
        PiperSpeaker.preload(context, voice)
        if (!useMoonshine && !SpeechRecognizer.isRecognitionAvailable(context)) {
            listener.onTrouble("Download the on-device speech model in Settings → Voice to talk to Zara AI offline.")
            return false
        }
        return true
    }

    override fun listen(on: Boolean) {
        if (closed || on == listening) return
        listening = on
        if (!useMoonshine) {
            if (on) {
                stopSpeaking() // the system recogniser cannot hear past Zara AI's voice
                recognizer?.stop()
                recognizer = RecognizerEars(
                    context = context,
                    listener = listener,
                    shouldContinue = { listening && !speaking && !closed },
                    lastSpokenEndedAtMs = { lastSpokenEndedAtMs },
                    onNoiseTimeout = {
                        if (!closed && listening) {
                            listening = false
                            listener.onIdleNoiseTimeout()
                        }
                    },
                    onFatalError = { listening = false },
                ).also { it.start() }
            } else {
                recognizer?.stop()
                recognizer = null
            }
            return
        }
        if (on) {
            CommAudio.enter(context)
            mic.start()
        } else {
            mic.stop()
            synchronized(utterance) {
                utterance.reset()
                preRoll.clear()
            }
            inSpeech = false
            listener.onLevel(0f)
        }
    }

    private fun onMic(pcm: ByteArray, events: List<SpeechEvent>, level: Float) {
        if (!speaking) listener.onLevel(level)
        var ended = false
        synchronized(utterance) {
            for (e in events) when (e) {
                SpeechEvent.SpeechStart -> {
                    inSpeech = true
                    utteranceMs = 0
                    utterance.reset()
                    preRoll.forEach { utterance.write(it) }
                    preRoll.clear()
                    listener.onUserSpeech(true)
                    if (speaking && System.currentTimeMillis() - speakingSinceMs > AEC_SETTLE_MS) stopSpeaking()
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
        val audio = synchronized(utterance) {
            inSpeech = false
            utterance.toByteArray().also { utterance.reset() }
        }
        listener.onUserSpeech(false)
        if (audio.size < MicStream.RATE * 2 * MIN_UTTERANCE_MS / 1000) return
        listener.onHearing("…")
        scope.launch(Dispatchers.Default) {
            val text = runCatching { MoonshineStt.transcribe(context, audio) }
                .onFailure { Log.w(TAG, "transcription failed: ${it.message}") }
                .getOrNull()?.trim().orEmpty()
            listener.onHearing("")
            if (text.isNotEmpty() && !closed) listener.onHeard(text)
        }
    }

    override fun say(text: String) {
        if (closed || text.isBlank()) return
        stopSpeaking()
        speaking = true
        speakingSinceMs = System.currentTimeMillis()
        val done = { completed: Boolean ->
            if (speaking) {
                speaking = false
                if (completed) lastSpokenEndedAtMs = System.currentTimeMillis()
                listener.onLevel(0f)
                listener.onSpoken(completed)
            }
        }
        val containsTamilScript = text.any { it in '\u0B80'..'\u0BFF' }
        val useEnglishPiper = !prefersTamil && !containsTamilScript
        if (useMoonshine) CommAudio.enter(context)
        val piper = if (useEnglishPiper) {
            PiperSpeaker.speak(context, text, voice, voiceChat = useMoonshine) { done(true) }
        } else {
            false
        }
        if (!piper) {
            listener.onSpeaking(text)
            systemTts.speak(text, voice.id) { done(true) }
        }
    }

    override fun sayChunk(text: String, flush: Boolean) {
        if (closed || text.isBlank()) return
        if (flush) {
            stopSpeaking()
            speaking = true
            speakingSinceMs = System.currentTimeMillis()
            streamStarted = true
            synchronized(streamText) { streamText.setLength(0) }
            if (useMoonshine) CommAudio.enter(context)
        } else if (!speaking) {
            return
        }
        val combined = synchronized(streamText) {
            if (streamText.isNotEmpty()) streamText.append(' ')
            streamText.append(text.trim())
            streamText.toString()
        }
        listener.onSpeaking(combined)
        systemTts.speakChunk(text, voice.id, flush = flush)
    }

    override fun finishSayStream() {
        if (closed || !speaking || !streamStarted) return
        streamStarted = false
        systemTts.finishChunkStream {
            if (speaking) {
                speaking = false
                lastSpokenEndedAtMs = System.currentTimeMillis()
                listener.onLevel(0f)
                listener.onSpoken(true)
            }
        }
    }

    override fun stopSpeaking() {
        streamStarted = false
        if (!speaking) return
        speaking = false
        lastSpokenEndedAtMs = System.currentTimeMillis()
        PiperSpeaker.stop()
        systemTts.stop()
        listener.onLevel(0f)
        listener.onSpoken(false)
    }

    override fun close() {
        if (closed) return
        closed = true
        listen(false)
        stopSpeaking()
        recognizer?.stop()
        CommAudio.leave(context)
    }

    private companion object {
        const val TAG = "LocalVoice"
        const val PRE_ROLL_MS = 400
        const val MIN_UTTERANCE_MS = 350
        const val MAX_UTTERANCE_MS = 30_000
        const val AEC_SETTLE_MS = 500L
    }
}

/**
 * Android's speech recogniser as ears, for Tamil/Tanglish or phones without the Moonshine model.
 * Keeps continuous listening alive across silence/timeout pauses while [shouldContinue] holds.
 */
private class RecognizerEars(
    private val context: Context,
    private val listener: VoiceIo.Listener,
    private val shouldContinue: () -> Boolean,
    private val lastSpokenEndedAtMs: () -> Long,
    private val onNoiseTimeout: () -> Unit,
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
                noiseWatchdogRunnable?.let { main.removeCallbacks(it) }
                val watchdog = Runnable {
                    if (!stopped && !heardSpeechInTurn && latestPartial.isBlank()) {
                        Log.i("RecognizerEars", "No human speech within ${MAX_NO_SPEECH_TURN_MS}ms — entering standby")
                        clearTurnTimers()
                        runCatching { r.cancel() }
                        onNoiseTimeout()
                    }
                }
                noiseWatchdogRunnable = watchdog
                main.postDelayed(watchdog, MAX_NO_SPEECH_TURN_MS)
            }
            override fun onBeginningOfSpeech() {
                heardSpeechInTurn = true
                noiseWatchdogRunnable?.let { main.removeCallbacks(it) }
                listener.onUserSpeech(true)
            }
            override fun onRmsChanged(rmsdB: Float) = listener.onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = listener.onUserSpeech(false)
            override fun onError(error: Int) {
                listener.onLevel(0f)
                val hadSpeech = heardSpeechInTurn || latestPartial.isNotBlank()
                clearTurnTimers()
                if (stopped) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    -> {
                        if (!hadSpeech) {
                            consecutiveNoMatch++
                            if (consecutiveNoMatch >= MAX_CONSECUTIVE_NO_MATCH) {
                                Log.i("RecognizerEars", "Ambient noise without human speech ($consecutiveNoMatch cycles) — entering standby")
                                onNoiseTimeout()
                                return
                            }
                        } else {
                            consecutiveNoMatch = 0
                        }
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
                            onFatalError()
                        }
                    }
                    else -> {
                        Log.w("RecognizerEars", "recogniser fatal error $error")
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            listener.onTrouble("Microphone permission is needed for Tamil voice input.")
                        }
                        onFatalError()
                    }
                }
            }
            override fun onResults(results: Bundle?) {
                listener.onLevel(0f)
                clearTurnTimers()
                if (stopped) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (!text.isNullOrBlank()) {
                    consecutiveNoMatch = 0
                    listener.onHeard(text)
                } else {
                    consecutiveNoMatch++
                    if (consecutiveNoMatch >= MAX_CONSECUTIVE_NO_MATCH) {
                        onNoiseTimeout()
                    } else {
                        scheduleRestart(180L)
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: return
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
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 350L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 550L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
                .putExtra(RecognizerIntent.EXTRA_MASK_OFFENSIVE_WORDS, false)
                .apply {
                    if (useTamilStt) {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
                        }
                    } else {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                },
        )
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
        const val SPEAKER_TAIL_SETTLE_MS = 280L
        const val PARTIAL_STABLE_MS = 650L
        const val MAX_NO_SPEECH_TURN_MS = 8_500L
        const val MAX_CONSECUTIVE_NO_MATCH = 3
    }
}
