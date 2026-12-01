package com.aura.aura_ui.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.voice.vad.SegmenterConfig
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.zara.ZaraConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Ultra-lightweight Standby ("IDLE") voice wake monitor for Zara AI.
 *
 * Uses Silero VAD + 90 Hz HPF + Android hardware NoiseSuppressor so background noise (fans, AC,
 * distant TV) costs zero STT calls and keeps UI in Standby. The moment a human actually speaks,
 * performs one quick wake-phrase verification ("Hey Zara", "Okay Zara", "Zara", "Hey AURA", Tamil "ஜாரா").
 * If matched, invokes [onWake] with any trailing command already spoken after the wake word.
 */
class StandbyWakeListener(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    data class WakeMatch(val trailingCommand: String?)

    @Volatile private var active = false
    @Volatile private var verifyJob: Job? = null
    @Volatile private var mic: MicStream? = null

    fun start(onWake: (trailingCommand: String?) -> Unit) {
        if (active) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return
        if (!SpeechRecognizer.isRecognitionAvailable(context) && !MoonshineStt.isAvailable(context)) return

        active = true
        Log.i(TAG, "👂 Standby wake monitor armed (say \"Hey Zara\" / \"Okay Zara\")")
        armMicLoop(onWake)
    }

    fun stop() {
        if (!active && mic == null && verifyJob == null) return
        active = false
        verifyJob?.cancel()
        verifyJob = null
        mic?.stop()
        mic = null
        Log.d(TAG, "Standby wake monitor disarmed")
    }

    /** Stop AND wait briefly for AudioRecord release before active mic re-opens. */
    suspend fun stopAndAwaitRelease() {
        active = false
        verifyJob?.cancel()
        verifyJob = null
        val currentMic = mic
        mic = null
        currentMic?.stopAndAwaitRelease()
    }

    private fun armMicLoop(onWake: (trailingCommand: String?) -> Unit) {
        if (!active) return
        val prefersTamil = ZaraConfigStore.prefersTamil(context)
        val useMoonshine = !prefersTamil && MoonshineStt.isAvailable(context)
        val buffer = ByteArrayOutputStream()
        var speechActive = false
        var speechMs = 0

        val stream = MicStream(
            context = context,
            scope = scope,
            onChunk = { pcm, events, _ ->
                if (!active || verifyJob?.isActive == true) return@MicStream
                for (event in events) when (event) {
                    SpeechEvent.SpeechStart -> {
                        if (useMoonshine) {
                            speechActive = true
                            speechMs = 0
                            buffer.reset()
                        } else {
                            // Human speech detected: release AudioRecord immediately and verify wake phrase via STT.
                            speechActive = true
                            triggerSttVerification(onWake)
                            return@MicStream
                        }
                    }
                    SpeechEvent.SpeechEnd -> {
                        if (useMoonshine && speechActive) {
                            speechActive = false
                            val pcmBytes = buffer.toByteArray()
                            buffer.reset()
                            triggerMoonshineVerification(pcmBytes, onWake)
                        }
                    }
                }
                if (useMoonshine && speechActive) {
                    buffer.write(pcm)
                    speechMs += MicStream.CHUNK_MS
                    if (speechMs >= 2_400) {
                        speechActive = false
                        val pcmBytes = buffer.toByteArray()
                        buffer.reset()
                        triggerMoonshineVerification(pcmBytes, onWake)
                    }
                }
            },
            segmenterConfig = SegmenterConfig(
                startThreshold = 0.65f,
                endThreshold = 0.45f,
                minSpeechMs = 112,
                silenceEndMs = 420,
            ),
        )
        mic = stream
        stream.start()
    }

    private fun triggerMoonshineVerification(pcmBytes: ByteArray, onWake: (String?) -> Unit) {
        if (!active || verifyJob?.isActive == true) return
        verifyJob = scope.launch(Dispatchers.Default) {
            val heard = runCatching { MoonshineStt.transcribe(context, pcmBytes) }.getOrNull()
            val match = heard?.let(::extractWakeCommand)
            if (match != null && active) {
                Log.i(TAG, "⚡ Standby wake word matched (Moonshine): \"$heard\"")
                stopAndAwaitRelease()
                scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
            }
        }
    }

    private fun triggerSttVerification(onWake: (String?) -> Unit) {
        if (!active || verifyJob?.isActive == true) return
        verifyJob = scope.launch(Dispatchers.IO) {
            val currentMic = mic
            mic = null
            currentMic?.stopAndAwaitRelease()
            delay(50L)
            if (!active) return@launch

            val heard = verifyWakePhraseWithStt(context)
            val match = heard?.let(::extractWakeCommand)
            if (match != null && active) {
                Log.i(TAG, "⚡ Standby wake word matched: \"$heard\" → trailing=\"${match.trailingCommand}\"")
                active = false
                scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
                return@launch
            }
            if (active && isActive) {
                delay(300L)
                if (active) armMicLoop(onWake)
            }
        }
    }

    companion object {
        private const val TAG = "StandbyWakeListener"
        private val WAKE_PREFIX_REGEX = Regex(
            pattern = "^(?:(?:hey|ok|okay|hi|hello)\\s+)?(?:zara|sara|zahra|jara|aura|ஜாரா|ஹே\\s*ஜாரா|ஓகே\\s*ஜாரா|சாரா)(?:\\s*[,:.!?-]+|\\s+|\$)",
            options = setOf(RegexOption.IGNORE_CASE),
        )
        private val WAKE_CONTAINS_REGEX = Regex(
            pattern = "(?:\\b(?:hey|ok|okay|hi)\\s+(?:zara|sara|zahra|jara|aura)\\b|\\b(?:zara|zahra|jara)\\b|ஜாரா|ஹே\\s*ஜாரா|ஓகே\\s*ஜாரா)",
            options = setOf(RegexOption.IGNORE_CASE),
        )

        /**
         * Returns [WakeMatch] if [transcript] addresses Zara/AURA (e.g. "Hey Zara", "Okay Zara", "Zara",
         * "ஜாரா", or "Okay Zara call Amma"), extracting any command spoken right after the wake phrase.
         */
        fun extractWakeCommand(transcript: String): WakeMatch? {
            val clean = transcript.trim()
            if (clean.isEmpty()) return null
            val prefixMatch = WAKE_PREFIX_REGEX.find(clean)
            if (prefixMatch != null) {
                val remainder = clean.substring(prefixMatch.range.last + 1).trim()
                return WakeMatch(trailingCommand = remainder.takeIf { it.isNotEmpty() })
            }
            val innerMatch = WAKE_CONTAINS_REGEX.find(clean) ?: return null
            val after = clean.substring(innerMatch.range.last + 1).trim()
            return WakeMatch(trailingCommand = after.takeIf { it.isNotEmpty() })
        }

        /**
         * Run a single quiet SpeechRecognizer verification burst (~3.5s cap). Safe across any caller
         * that has already stopped & released its AudioRecord.
         */
        suspend fun verifyWakePhraseWithStt(context: Context): String? {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
            val main = Handler(Looper.getMainLooper())
            return withTimeoutOrNull(3_600L) {
                suspendCancellableCoroutine<String?> { cont ->
                    var sr: SpeechRecognizer? = null
                    var settled = false
                    var latestPartial = ""
                    var partialFlushRunnable: Runnable? = null

                    fun finish(text: String?) {
                        if (settled) return
                        settled = true
                        partialFlushRunnable?.let { main.removeCallbacks(it) }
                        partialFlushRunnable = null
                        sr?.let { runCatching { it.cancel(); it.destroy() } }
                        sr = null
                        if (cont.isActive) cont.resume(text)
                    }

                    main.post {
                        if (!cont.isActive) return@post
                        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                        if (r == null) {
                            finish(null)
                            return@post
                        }
                        sr = r
                        r.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) {}
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() {}
                            override fun onError(error: Int) {
                                val fallback = latestPartial.takeIf { extractWakeCommand(it) != null }
                                finish(fallback)
                            }
                            override fun onResults(results: Bundle?) {
                                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()?.trim()
                                    ?: latestPartial.takeIf { it.isNotBlank() }
                                finish(text)
                            }
                            override fun onPartialResults(partialResults: Bundle?) {
                                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()?.trim() ?: return
                                if (p.isNotEmpty()) {
                                    latestPartial = p
                                    partialFlushRunnable?.let { main.removeCallbacks(it) }
                                    val flush = Runnable {
                                        if (!settled) runCatching { r.stopListening() }
                                    }
                                    partialFlushRunnable = flush
                                    main.postDelayed(flush, 480L)
                                }
                            }
                            override fun onEvent(eventType: Int, params: Bundle?) {}
                        })

                        val langTag = if (ZaraConfigStore.prefersTamil(context)) "ta-IN" else "en-IN"
                        r.startListening(
                            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 250L)
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 420L)
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 350L)
                                .apply {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                        ZaraConfigStore.prefersTamil(context)
                                    ) {
                                        putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
                                    }
                                },
                        )
                    }

                    cont.invokeOnCancellation {
                        main.post { finish(null) }
                    }
                }
            }
        }
    }
}
