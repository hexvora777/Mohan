package com.aura.aura_ui.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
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
import com.aura.aura_ui.zara.AudioTranscriber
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
import java.io.OutputStream
import kotlin.coroutines.resume

/**
 * Dual hybrid silent Standby & Background wake-word detector supporting BOTH:
 * 1. **Offline 80 ms neural ONNX `"Hey AURA"`** ([OwwAuraEngine], `assets/wakeword/hey_aura.onnx`),
 *    which works reliably offline and on lock screen with zero cloud dependency.
 * 2. **Silent VAD + 1.2s pre-roll `"Hey Zara"`** (`ஹே ஜாரா` / `ஏய் ஜாரா`), verified via
 *    [AudioTranscriber.checkHeyZaraWake] when online, [MoonshineStt] when offline English, or Android
 *    13+ `EXTRA_AUDIO_SOURCE` pipe when supported — with ZERO "toi toi" chime polling.
 *
 * Both detectors share a SINGLE `AudioRecord` ([MicStream]) capture stream cleanly with retry logic
 * across transitions so no two `AudioRecord` instances ever contend for the microphone.
 */
class StandbyWakeListener(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onlyWhenScreenUnlocked: Boolean = false,
) {
    data class WakeMatch(val trailingCommand: String?)

    @Volatile private var active = false
    @Volatile private var armJob: Job? = null
    @Volatile private var verifyJob: Job? = null
    @Volatile private var mic: MicStream? = null
    @Volatile private var owwEngine: OwwAuraEngine? = null
    @Volatile private var owwEngineLoaded = false

    private val bufferLock = Any()
    @Volatile private var pipeOut: OutputStream? = null
    private val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_CHUNKS + 2)
    private var clipBuf: ByteArrayOutputStream? = null
    private var capturingClip = false
    private var capturedMs = 0

    fun start(onWake: (trailingCommand: String?) -> Unit) {
        if (active) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return

        active = true
        armJob?.cancel()
        armJob = scope.launch(Dispatchers.IO) {
            if (!owwEngineLoaded) {
                owwEngineLoaded = true
                owwEngine = OwwAuraEngine.createIfAvailable(context)
            }
            owwEngine?.reset()

            val canOww = owwEngine != null
            val canTranscribe = AudioTranscriber.isAvailable(context)
            val canMoonshine = !ZaraConfigStore.prefersTamil(context) && MoonshineStt.isAvailable(context)
            val canPipe = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                pipeSupported && SpeechRecognizer.isRecognitionAvailable(context)
            if (!canOww && !canTranscribe && !canMoonshine && !canPipe) {
                Log.w(TAG, "Standby wake not armed: no offline ONNX / API / pipe verifier available")
                active = false
                return@launch
            }

            if (!active) return@launch
            Log.i(
                TAG,
                "👂 Silent standby wake armed (HeyAURA_ONNX=$canOww, HeyZara_Cloud=$canTranscribe, pipe=$canPipe)",
            )
            armSilentVadLoop(onWake)
        }
    }

    fun stop() {
        active = false
        armJob?.cancel()
        armJob = null
        verifyJob?.cancel()
        verifyJob = null
        closePipeOutput()
        mic?.stop()
        mic = null
        resetBuffers()
        Log.d(TAG, "Standby wake listener stopped")
    }

    suspend fun stopAndAwaitRelease(cancelVerify: Boolean = true) {
        active = false
        armJob?.cancel()
        armJob = null
        if (cancelVerify) {
            verifyJob?.cancel()
        }
        verifyJob = null
        closePipeOutput()
        val currentMic = mic
        mic = null
        currentMic?.stopAndAwaitRelease()
        resetBuffers()
    }

    fun release() {
        stop()
        owwEngine?.close()
        owwEngine = null
        owwEngineLoaded = false
    }

    private fun resetBuffers() {
        synchronized(bufferLock) {
            preRoll.clear()
            clipBuf = null
            capturingClip = false
            capturedMs = 0
        }
    }

    private fun closePipeOutput() {
        synchronized(bufferLock) {
            runCatching { pipeOut?.close() }
            pipeOut = null
        }
    }

    private fun isEligibleToVerify(): Boolean {
        if (onlyWhenScreenUnlocked) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            if (pm?.isInteractive != true || km?.isKeyguardLocked == true) return false
        }
        val am = context.getSystemService(AudioManager::class.java)
        if (am != null && (
                am.mode == AudioManager.MODE_IN_CALL ||
                    am.mode == AudioManager.MODE_RINGTONE ||
                    am.mode == AudioManager.MODE_IN_COMMUNICATION
                )
        ) {
            return false
        }
        return true
    }

    private suspend fun armSilentVadLoop(onWake: (String?) -> Unit) {
        if (!active) return

        val stream = MicStream(
            context = context,
            scope = scope,
            onChunk = { pcm, events, _ ->
                if (!active || !isEligibleToVerify()) return@MicStream

                // 1. Offline 80 ms neural ONNX check for "Hey AURA" (works anywhere offline/locked)
                if (owwEngine?.acceptPcm16Le(pcm) == true) {
                    active = false
                    synchronized(bufferLock) {
                        capturingClip = false
                        clipBuf = null
                        runCatching { pipeOut?.close() }
                        pipeOut = null
                    }
                    verifyJob?.cancel()
                    scope.launch(Dispatchers.IO) {
                        stopAndAwaitRelease()
                        scope.launch(Dispatchers.Main) { onWake(null) }
                    }
                    return@MicStream
                }

                // 2. Silero VAD clip capture for "Hey Zara"
                var finalizedClip: ByteArray? = null
                synchronized(bufferLock) {
                    val verifyingBusy = verifyJob?.isActive == true
                    for (event in events) when (event) {
                        SpeechEvent.SpeechStart -> {
                            if (!capturingClip && !verifyingBusy && hasHeyZaraVerifier()) {
                                capturingClip = true
                                capturedMs = 0
                                if (shouldUseClipBuffer()) {
                                    val out = ByteArrayOutputStream(MicStream.RATE * 4)
                                    for (chunk in preRoll) out.write(chunk)
                                    preRoll.clear()
                                    clipBuf = out
                                } else {
                                    val preChunks = preRoll.toList()
                                    preRoll.clear()
                                    clipBuf = null
                                    launchPipeVerification(preChunks, onWake)
                                }
                            }
                        }
                        SpeechEvent.SpeechEnd -> {
                            if (capturingClip) {
                                capturingClip = false
                                finalizedClip = clipBuf?.toByteArray()
                                clipBuf = null
                                runCatching { pipeOut?.close() }
                                pipeOut = null
                            }
                        }
                    }

                    if (capturingClip) {
                        capturedMs += MicStream.CHUNK_MS
                        val pipe = pipeOut
                        if (pipe != null) {
                            if (runCatching { pipe.write(pcm) }.isFailure || capturedMs >= MAX_PIPE_UTTERANCE_MS) {
                                capturingClip = false
                                runCatching { pipe.close() }
                                pipeOut = null
                            }
                        } else if (clipBuf != null) {
                            clipBuf?.write(pcm)
                            if (capturedMs >= MAX_CLIP_UTTERANCE_MS) {
                                capturingClip = false
                                finalizedClip = clipBuf?.toByteArray()
                                clipBuf = null
                            }
                        }
                    } else {
                        preRoll.addLast(pcm)
                        while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    }
                }

                finalizedClip?.let { clip ->
                    if (clip.isNotEmpty()) verifyBufferedClip(clip, onWake)
                }
            },
            segmenterConfig = SegmenterConfig(
                startThreshold = 0.34f,
                endThreshold = 0.22f,
                minSpeechMs = 64,
                silenceEndMs = 850,
            ),
            audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        mic = stream

        // Retry cleanly while any outgoing AudioRecord finishes tearing down on Dispatchers.IO.
        var attempt = 0
        while (active && scope.isActive && attempt < 5) {
            if (stream.start() && stream.running) return
            attempt++
            delay(180L)
        }
        if (!stream.running) {
            Log.w(TAG, "Standby MicStream could not acquire AudioRecord after retries")
            mic = null
        }
    }

    private fun hasHeyZaraVerifier(): Boolean =
        shouldUseClipBuffer() ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                pipeSupported && SpeechRecognizer.isRecognitionAvailable(context))

    private fun shouldUseClipBuffer(): Boolean {
        if (AudioTranscriber.isAvailable(context)) return true
        if (!ZaraConfigStore.prefersTamil(context) && MoonshineStt.isAvailable(context)) return true
        return false
    }

    private fun verifyBufferedClip(clipPcm: ByteArray, onWake: (String?) -> Unit) {
        if (!active || verifyJob?.isActive == true) return
        verifyJob = scope.launch(Dispatchers.IO) {
            if (!active) return@launch
            var match: WakeMatch? = null

            if (AudioTranscriber.isAvailable(context)) {
                match = AudioTranscriber.checkHeyZaraWake(context, clipPcm)
            }
            if (match == null && !ZaraConfigStore.prefersTamil(context) && MoonshineStt.isAvailable(context)) {
                val heard = runCatching { MoonshineStt.transcribe(context, clipPcm) }.getOrNull()
                match = heard?.let(::extractWakeCommand)
            }

            if (match != null && active) {
                Log.i(TAG, "⚡ Wake word matched (Hey Zara): trailing='${match.trailingCommand}'")
                stopAndAwaitRelease(cancelVerify = false)
                scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
            }
        }
    }

    private fun launchPipeVerification(preChunks: List<ByteArray>, onWake: (String?) -> Unit) {
        if (!active || verifyJob?.isActive == true) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !pipeSupported) return

        verifyJob = scope.launch(Dispatchers.IO) {
            if (!active) return@launch
            val pipe = runCatching { ParcelFileDescriptor.createReliablePipe() }.getOrNull() ?: return@launch
            val readFd = pipe[0]
            val writeFd = pipe[1]
            val outStream = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
            val bufferedOk = runCatching {
                for (chunk in preChunks) outStream.write(chunk)
                synchronized(bufferLock) { pipeOut = outStream }
            }.isSuccess
            if (!bufferedOk) {
                runCatching { readFd.close() }
                runCatching { outStream.close() }
                return@launch
            }

            val pipeResult = verifyWakeViaAudioPipe(context, readFd)
            closePipeOutput()

            if (pipeResult.pipeRejected) {
                Log.w(TAG, "EXTRA_AUDIO_SOURCE rejected by device STT (err=${pipeResult.errorCode}); Hey AURA ONNX stays active")
                pipeSupported = false
                return@launch
            }

            val heard = pipeResult.transcript
            val match = heard?.let(::extractWakeCommand)
            if (match != null && active) {
                Log.i(TAG, "⚡ Wake word matched (Pipe): \"$heard\"")
                stopAndAwaitRelease(cancelVerify = false)
                scope.launch(Dispatchers.Main) { onWake(match.trailingCommand) }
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
        private const val PRE_ROLL_CHUNKS = 30 // ~1,200 ms pre-roll so "Hey" is never clipped
        private const val MAX_CLIP_UTTERANCE_MS = 7_500
        private const val MAX_PIPE_UTTERANCE_MS = 8_000
        @Volatile var pipeSupported = true

        /**
         * **"Hey Zara"** text matcher (including close phonetic STT renderings like "Hey Sarah",
         * "Hey Zahra", "Hey Zora", "ஹே ஜாரா", while rejecting bare "Zara", "Okay Zara", etc.).
         */
        private val HEY_ZARA_PREFIX_REGEX = Regex(
            pattern = "^(?:hey|ey|hay|a|ஹே|ஏய்|ஏ)\\s*[,.-]*\\s*(?:zara|zahra|zora|jara|sara|sarah|sora|ஜாரா|ஜரா|சாரா)(?:\\s*[,:.!?-]+|\\s+|\$)",
            options = setOf(RegexOption.IGNORE_CASE),
        )
        private val HEY_ZARA_INNER_REGEX = Regex(
            pattern = "(?:\\b(?:hey|ey)\\s*[,.-]*\\s*(?:zara|zahra|zora|jara|sara|sarah)\\b|(?:ஹே|ஏய்|ஏ)\\s*(?:ஜாரா|ஜரா|சாரா))",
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
                        runCatching { readFd.close() }
                    }
                    cont.invokeOnCancellation {
                        main.post { finish(PipeSttResult(null)) }
                    }
                }
            } ?: PipeSttResult(null)
        }
    }
}
