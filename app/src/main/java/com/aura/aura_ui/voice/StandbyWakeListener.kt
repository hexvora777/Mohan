package com.aura.aura_ui.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agent.voice.vad.SegmenterConfig
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.zara.ZaraConfigStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.coroutines.resume

/**
 * Standby ("IDLE") wake-word listener supporting **ONLY "Hey Zara"** (and its direct Tamil STT
 * spellings such as "ஹே ஜாரா").
 *
 * Strategy to never clip the opening "Hey":
 * 1. On Android 13+ (API 33+), runs hardware NoiseSuppressor + Silero VAD (`VOICE_RECOGNITION`)
 *    keeping a 900 ms PCM circular pre-roll. When speech begins, streams the pre-roll + live
 *    audio into `SpeechRecognizer` via `RecognizerIntent.EXTRA_AUDIO_SOURCE` (`ParcelFileDescriptor`
 *    pipe) so "Hey..." is never lost during STT startup.
 * 2. If the OEM/device refuses `EXTRA_AUDIO_SOURCE` (or API < 33), falls back seamlessly to a
 *    quiet `SpeechRecognizer` Standby loop (UI stays calm in `IDLE` and only wakes on "Hey Zara").
 */
class StandbyWakeListener(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onlyWhenScreenUnlocked: Boolean = false,
) {
    data class WakeMatch(val trailingCommand: String?)

    @Volatile private var active = false
    @Volatile private var loopJob: Job? = null
    @Volatile private var mic: MicStream? = null

    private val pipeLock = Any()
    @Volatile private var pipeOut: OutputStream? = null
    private val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_CHUNKS + 2)

    fun start(onWake: (trailingCommand: String?) -> Unit) {
        if (active) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return
        if (!SpeechRecognizer.isRecognitionAvailable(context) && !MoonshineStt.isAvailable(context)) return

        active = true
        Log.i(TAG, "👂 Standby wake listener armed — ONLY \"Hey Zara\" (pipeSupported=$pipeSupported)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && pipeSupported) {
            armVadPipeLoop(onWake)
        } else {
            armQuietDirectLoop(onWake)
        }
    }

    fun stop() {
        if (!active && mic == null && loopJob == null) return
        active = false
        loopJob?.cancel()
        loopJob = null
        closePipeOutput()
        mic?.stop()
        mic = null
        synchronized(pipeLock) { preRoll.clear() }
        Log.d(TAG, "Standby wake listener stopped")
    }

    suspend fun stopAndAwaitRelease() {
        active = false
        loopJob?.cancel()
        loopJob = null
        closePipeOutput()
        val currentMic = mic
        mic = null
        currentMic?.stopAndAwaitRelease()
        synchronized(pipeLock) { preRoll.clear() }
    }

    private fun closePipeOutput() {
        synchronized(pipeLock) {
            runCatching { pipeOut?.close() }
            pipeOut = null
        }
    }

    private fun isEligibleToVerify(): Boolean {
        if (!onlyWhenScreenUnlocked) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        return pm?.isInteractive == true && km?.isKeyguardLocked == false
    }

    private fun armVadPipeLoop(onWake: (String?) -> Unit) {
        if (!active) return
        var streamingPipe = false
        var activeMs = 0

        val stream = MicStream(
            context = context,
            scope = scope,
            onChunk = { pcm, events, _ ->
                if (!active) return@MicStream
                for (event in events) when (event) {
                    SpeechEvent.SpeechStart -> {
                        if (!streamingPipe && isEligibleToVerify()) {
                            streamingPipe = true
                            activeMs = 0
                            beginPipeVerification(onWake)
                        }
                    }
                    SpeechEvent.SpeechEnd -> {
                        if (streamingPipe) {
                            streamingPipe = false
                            closePipeOutput()
                        }
                    }
                }
                if (streamingPipe) {
                    val failed = synchronized(pipeLock) {
                        val out = pipeOut
                        if (out == null) {
                            true
                        } else {
                            runCatching { out.write(pcm) }.isFailure
                        }
                    }
                    activeMs += MicStream.CHUNK_MS
                    if (failed || activeMs >= MAX_PIPE_UTTERANCE_MS) {
                        streamingPipe = false
                        closePipeOutput()
                    }
                } else {
                    synchronized(pipeLock) {
                        preRoll.addLast(pcm)
                        while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    }
                }
            },
            segmenterConfig = SegmenterConfig(
                startThreshold = 0.45f,
                endThreshold = 0.32f,
                minSpeechMs = 64,
                silenceEndMs = 520,
            ),
            audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        mic = stream
        stream.start()
    }

    private fun beginPipeVerification(onWake: (String?) -> Unit) {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch(Dispatchers.IO) {
            if (!active) return@launch
            val preChunks = synchronized(pipeLock) {
                val copy = preRoll.toList()
                preRoll.clear()
                copy
            }
            val prefersTamil = ZaraConfigStore.prefersTamil(context)
            if (!prefersTamil && MoonshineStt.isAvailable(context)) {
                val outBuf = ByteArrayOutputStream()
                preChunks.forEach { outBuf.write(it) }
                // Wait briefly up to 1.8s via buffer accumulation fallback if needed — Moonshine path
                val heard = runCatching { MoonshineStt.transcribe(context, outBuf.toByteArray()) }.getOrNull()
                val match = heard?.let(::extractWakeCommand)
                if (match != null && active) {
                    stopAndAwaitRelease()
                    scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
                }
                return@launch
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@launch
            val pipe = runCatching { ParcelFileDescriptor.createReliablePipe() }.getOrNull() ?: return@launch
            val readFd = pipe[0]
            val writeFd = pipe[1]
            val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val bufferedOk = runCatching {
                for (chunk in preChunks) outStream.write(chunk)
                synchronized(pipeLock) { pipeOut = outStream }
            }.isSuccess
            if (!bufferedOk) {
                runCatching { readFd.close() }
                runCatching { outStream.close() }
                return@launch
            }

            val pipeResult = verifyWakeViaAudioPipe(context, readFd)
            closePipeOutput()

            if (pipeResult.pipeRejected) {
                Log.w(TAG, "EXTRA_AUDIO_SOURCE rejected by device STT (err=${pipeResult.errorCode}); switching to direct quiet standby")
                pipeSupported = false
                if (active) {
                    val m = mic
                    mic = null
                    m?.stopAndAwaitRelease()
                    delay(80L)
                    if (active) armQuietDirectLoop(onWake)
                }
                return@launch
            }

            val heard = pipeResult.transcript
            val match = heard?.let(::extractWakeCommand)
            if (match != null && active) {
                Log.i(TAG, "⚡ Wake word matched (Pipe): \"$heard\"")
                stopAndAwaitRelease()
                scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
            }
        }
    }

    private fun armQuietDirectLoop(onWake: (String?) -> Unit) {
        loopJob?.cancel()
        loopJob = scope.launch(Dispatchers.IO) {
            var emptyCycles = 0
            while (isActive && active) {
                if (!isEligibleToVerify()) {
                    delay(600L)
                    continue
                }
                val heard = verifyWakeDirectQuiet(context)
                if (!active || !isActive) break
                val match = heard?.let(::extractWakeCommand)
                if (match != null) {
                    Log.i(TAG, "⚡ Wake word matched (Direct Standby): \"$heard\"")
                    active = false
                    scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
                    return@launch
                }
                if (heard.isNullOrBlank()) {
                    emptyCycles++
                    delay(if (emptyCycles >= 3) 900L else 300L)
                } else {
                    emptyCycles = 0
                    delay(200L)
                }
            }
        }
    }

    private data class PipeSttResult(
        val transcript: String?,
        val pipeRejected: Boolean = false,
        val errorCode: Int = 0,
    )

    companion object {
        private const val TAG = "StandbyWakeListener"
        private const val PRE_ROLL_CHUNKS = 22 // ~880 ms pre-roll so "Hey" is never clipped
        private const val MAX_PIPE_UTTERANCE_MS = 3_400
        @Volatile var pipeSupported = true

        /**
         * Strict **"Hey Zara" ONLY** wake matcher (rejects bare "zara", "okay zara", "hi zara",
         * and "hey aura" so normal speech never falsely wakes Zara).
         */
        private val HEY_ZARA_PREFIX_REGEX = Regex(
            pattern = "^(?:hey|ey|ஹே|ஏய்|ஏ)\\s*[,.-]*\\s*(?:zara|zahra|jara|sara|sarah|ஜாரா|ஜரா|சாரா)(?:\\s*[,:.!?-]+|\\s+|\$)",
            options = setOf(RegexOption.IGNORE_CASE),
        )
        private val HEY_ZARA_INNER_REGEX = Regex(
            pattern = "(?:\\bhey\\s*[,.-]*\\s*(?:zara|zahra|jara|sara)\\b|(?:ஹே|ஏய்|ஏ)\\s*(?:ஜாரா|ஜரா|சாரா))",
            options = setOf(RegexOption.IGNORE_CASE),
        )

        fun extractWakeCommand(transcript: String): WakeMatch? {
            val clean = transcript.trim()
            if (clean.isEmpty()) return null
            val prefixMatch = HEY_ZARA_PREFIX_REGEX.find(clean)
            if (prefixMatch != null) {
                val remainder = clean.substring(prefixMatch.range.last + 1).trim()
                return WakeMatch(trailingCommand = remainder.takeIf { it.isNotEmpty() })
            }
            val innerMatch = HEY_ZARA_INNER_REGEX.find(clean) ?: return null
            val remainder = clean.substring(innerMatch.range.last + 1).trim()
            return WakeMatch(trailingCommand = remainder.takeIf { it.isNotEmpty() })
        }

        private suspend fun verifyWakeViaAudioPipe(
            context: Context,
            readFd: ParcelFileDescriptor,
        ): PipeSttResult {
            val main = Handler(Looper.getMainLooper())
            return withTimeoutOrNull(4_200L) {
                suspendCancellableCoroutine<PipeSttResult> { cont ->
                    var sr: SpeechRecognizer? = null
                    var settled = false
                    var latestPartial = ""
                    var readyCalled = false

                    fun finish(res: PipeSttResult) {
                        if (settled) return
                        settled = true
                        sr?.let { runCatching { it.cancel(); it.destroy() } }
                        sr = null
                        runCatching { readFd.close() }
                        if (cont.isActive) cont.resume(res)
                    }

                    main.post {
                        if (!cont.isActive) {
                            runCatching { readFd.close() }
                            return@post
                        }
                        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                        if (r == null) {
                            finish(PipeSttResult(null, pipeRejected = true, errorCode = -1))
                            return@post
                        }
                        sr = r
                        r.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) { readyCalled = true }
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() {}
                            override fun onError(error: Int) {
                                val partialMatch = latestPartial.takeIf { extractWakeCommand(it) != null }
                                if (partialMatch != null) {
                                    finish(PipeSttResult(partialMatch))
                                    return
                                }
                                val rejected = !readyCalled && (
                                    error == SpeechRecognizer.ERROR_CLIENT ||
                                        error == SpeechRecognizer.ERROR_AUDIO ||
                                        error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                                    )
                                finish(PipeSttResult(null, pipeRejected = rejected, errorCode = error))
                            }
                            override fun onResults(results: Bundle?) {
                                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()?.trim()
                                    ?: latestPartial.takeIf { it.isNotBlank() }
                                finish(PipeSttResult(text))
                            }
                            override fun onPartialResults(partialResults: Bundle?) {
                                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                    ?.firstOrNull()?.trim() ?: return
                                if (p.isNotEmpty()) latestPartial = p
                            }
                            override fun onEvent(eventType: Int, params: Bundle?) {}
                        })

                        val langTag = if (ZaraConfigStore.prefersTamil(context)) "ta-IN" else "en-IN"
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, MicStream.RATE)
                        r.startListening(intent)
                        // Pipe reader fd has now been parcelled over Binder to the system STT service.
                        runCatching { readFd.close() }
                    }
                    cont.invokeOnCancellation {
                        main.post { finish(PipeSttResult(null)) }
                    }
                }
            } ?: PipeSttResult(null)
        }

        private suspend fun verifyWakeDirectQuiet(context: Context): String? {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
            val main = Handler(Looper.getMainLooper())
            return withTimeoutOrNull(5_500L) {
                suspendCancellableCoroutine<String?> { cont ->
                    var sr: SpeechRecognizer? = null
                    var settled = false
                    var latestPartial = ""
                    var partialFlush: Runnable? = null

                    fun finish(text: String?) {
                        if (settled) return
                        settled = true
                        partialFlush?.let { main.removeCallbacks(it) }
                        partialFlush = null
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
                                finish(latestPartial.takeIf { extractWakeCommand(it) != null })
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
                                if (p.isNotEmpty() && p != latestPartial) {
                                    latestPartial = p
                                    partialFlush?.let { main.removeCallbacks(it) }
                                    val flush = Runnable {
                                        if (!settled) runCatching { r.stopListening() }
                                    }
                                    partialFlush = flush
                                    main.postDelayed(flush, 650L)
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
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 350L)
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
                                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L),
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
