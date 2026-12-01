package com.aura.aura_ui.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.voice.vad.SileroVadScorer
import java.nio.FloatBuffer

/**
 * Offline openWakeWord neural classifier engine for **"Hey AURA"** (`wakeword/hey_aura.onnx`).
 *
 * Designed to share the single 16 kHz mono PCM stream captured by [StandbyWakeListener] so both
 * 80 ms offline **"Hey AURA"** neural detection and **"Hey Zara"** speech verification run side-by-side
 * with zero duplicate `AudioRecord` mic conflicts.
 */
internal class OwwAuraEngine private constructor(
    context: Context,
    private val threshold: Float = DEFAULT_THRESHOLD,
) {
    private val env = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embedSession: OrtSession
    private val wakeSession: OrtSession
    private val wakeInput: String
    private val featureFrames: Int
    private val vad = SileroVadScorer(context)
    private val speech = RecentSpeech(vad, minProb = 0.38f)
    private val features: OwwFeatures
    private val onnxLock = Any()
    @Volatile private var closed = false

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
        }
        fun load(name: String): OrtSession = env.createSession(
            context.assets.open("$ASSET_DIR/$name").use { it.readBytes() },
            opts,
        )
        melSession = load("melspectrogram.onnx")
        embedSession = load("embedding_model.onnx")
        wakeSession = load(CLASSIFIER)
        val info = wakeSession.inputInfo.entries.first()
        wakeInput = info.key
        featureFrames = ((info.value.info as TensorInfo).shape[1]).toInt()
        require(featureFrames > 0) { "$CLASSIFIER has no fixed window length" }
        features = OwwFeatures(::mel, ::embed, featureFrames)
        Log.i(TAG, "✅ Offline openWakeWord engine loaded ($CLASSIFIER, frames=$featureFrames, threshold=$threshold)")
    }

    /** Reset streaming ring buffers for a clean standby turn. */
    fun reset() {
        synchronized(onnxLock) {
            if (closed) return
            speech.reset()
            features.reset()
        }
    }

    /**
     * Feed little-endian 16-bit 16 kHz mono PCM bytes; returns `true` when offline `"Hey AURA"`
     * scores `>= threshold` with recent speech confirmed by Silero VAD.
     */
    fun acceptPcm16Le(pcm: ByteArray): Boolean {
        if (closed || pcm.size < 2) return false
        synchronized(onnxLock) {
            if (closed) return false
            val count = pcm.size / 2
            val shorts = ShortArray(count) { i ->
                val lo = pcm[i * 2].toInt() and 0xFF
                val hi = pcm[i * 2 + 1].toInt() shl 8
                (lo or hi).toShort()
            }
            var hit = false
            speech.accept(shorts, count)
            features.accept(shorts, count) { window ->
                val score = classify(window)
                if (score >= threshold && speech.heard) {
                    Log.i(TAG, "⚡ Offline ONNX Hey AURA wake hit (score=%.2f)".format(score))
                    hit = true
                } else if (score >= NEAR_MISS) {
                    Log.d(TAG, "Hey AURA near miss: %.2f (speech=${speech.heard})".format(score))
                }
            }
            return hit
        }
    }

    fun close() {
        synchronized(onnxLock) {
            if (closed) return
            closed = true
            listOf(melSession, embedSession, wakeSession).forEach { runCatching { it.close() } }
            runCatching { vad.close() }
        }
    }

    private fun mel(samples: FloatArray): List<FloatArray> =
        tensor(samples, longArrayOf(1, samples.size.toLong())).use { x ->
            melSession.run(mapOf("input" to x)).use { out ->
                val fb = (out.get(0) as OnnxTensor).floatBuffer
                List(fb.remaining() / OwwFeatures.MEL_BINS) {
                    FloatArray(OwwFeatures.MEL_BINS) { fb.get() / 10f + 2f }
                }
            }
        }

    private fun embed(window: List<FloatArray>): FloatArray {
        val flat = FloatArray(OwwFeatures.MEL_WINDOW * OwwFeatures.MEL_BINS)
        window.forEachIndexed { i, row -> row.copyInto(flat, i * OwwFeatures.MEL_BINS) }
        val shape = longArrayOf(1, OwwFeatures.MEL_WINDOW.toLong(), OwwFeatures.MEL_BINS.toLong(), 1)
        return tensor(flat, shape).use { x ->
            embedSession.run(mapOf("input_1" to x)).use { out ->
                val fb = (out.get(0) as OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
    }

    private fun classify(window: List<FloatArray>): Float {
        val dim = window.first().size
        val flat = FloatArray(window.size * dim)
        window.forEachIndexed { i, e -> e.copyInto(flat, i * dim) }
        return tensor(flat, longArrayOf(1, window.size.toLong(), dim.toLong())).use { x ->
            wakeSession.run(mapOf(wakeInput to x)).use { out ->
                (out.get(0) as OnnxTensor).floatBuffer.get(0)
            }
        }
    }

    private fun tensor(data: FloatArray, shape: LongArray) =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    companion object {
        private const val TAG = "OwwAuraEngine"
        private const val ASSET_DIR = "wakeword"
        private const val CLASSIFIER = "hey_aura.onnx"
        const val DEFAULT_THRESHOLD = 0.5f
        private const val NEAR_MISS = 0.25f

        fun createIfAvailable(context: Context, threshold: Float = DEFAULT_THRESHOLD): OwwAuraEngine? =
            runCatching { OwwAuraEngine(context.applicationContext, threshold) }
                .onFailure { Log.w(TAG, "Offline hey_aura.onnx unavailable: ${it.message}") }
                .getOrNull()
    }
}
