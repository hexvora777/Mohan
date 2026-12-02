package com.aura.aura_ui.zara

import android.content.Context
import android.util.Log
import com.aura.aura_ui.agent.memory.PiiFirewall
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.data.preferences.DeveloperModeStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.util.UUID

/**
 * Unified privacy-safe diagnostic trace for ZARA AI's complete voice pipeline.
 *
 * Records all 16 audit dimensions per turn while strictly redacting PII, OTPs, API keys,
 * phone numbers, and private message contents via [PiiFirewall] and [SecretPatterns].
 * Persistence to disk is gated by [DeveloperModeStore] ("Developer mode").
 */
@Serializable
data class ZaraDiagnosticTrace(
    val turnId: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    // 1. Audio capture status
    val captureStatus: String = "unknown",
    // 2. Audio duration and format
    val audioDurationMs: Long = 0L,
    val audioFormat: String = "none",
    // 3. ASR partial transcript (redacted)
    val asrPartial: String = "",
    // 4. Final & original transcripts (redacted)
    val originalTranscript: String = "",
    val finalTranscript: String = "",
    // 5. Detected language
    val detectedLanguage: String = "UNKNOWN",
    // 6. Normalized transcript (redacted)
    val normalizedTranscript: String = "",
    // 7. AI input and relevant context identifiers
    val aiInputSummary: String = "",
    val contextIds: List<String> = emptyList(),
    // 8. Detected primary intent
    val detectedIntent: String = "UNKNOWN",
    // 9. Extracted entities (keys + redacted values)
    val extractedEntities: Map<String, String> = emptyMap(),
    // 10. Multi-task plan
    val multiTaskPlan: List<String> = emptyList(),
    // 11. Selected provider / model identifier
    val providerModel: String = "none",
    // 12. Generated tool arguments (redacted)
    val toolArguments: List<String> = emptyList(),
    // 13. MCP / native tool execution result (redacted)
    val toolResult: String = "",
    // 14. Response generation status
    val responseStatus: String = "pending",
    // 15. TTS status
    val ttsStatus: String = "none",
    // 16. Errors, timeout, and latency
    val errors: List<String> = emptyList(),
    val timeoutMs: Long = 0L,
    val totalLatencyMs: Long = 0L,
    val sttLatencyMs: Long = 0L,
    val nluLatencyMs: Long = 0L,
    val executionLatencyMs: Long = 0L,
) {
    /** Return a guaranteed privacy-safe copy safe for logs, exports, or developer views. */
    fun redacted(): ZaraDiagnosticTrace {
        val redactedEntities = extractedEntities.mapValues { (k, v) ->
            when {
                k.contains("message", ignoreCase = true) ||
                    k.contains("phone", ignoreCase = true) ||
                    k.contains("number", ignoreCase = true) -> "<redacted:${v.length}c>"
                else -> scrubText(v)
            }
        }
        return copy(
            asrPartial = scrubText(asrPartial),
            originalTranscript = scrubText(originalTranscript),
            finalTranscript = scrubText(finalTranscript),
            normalizedTranscript = scrubText(normalizedTranscript),
            aiInputSummary = scrubText(aiInputSummary),
            extractedEntities = redactedEntities,
            toolArguments = toolArguments.map(::scrubText),
            toolResult = scrubText(toolResult),
            errors = errors.map(::scrubText),
        )
    }

    companion object {
        internal fun scrubText(raw: String): String {
            if (raw.isBlank()) return ""
            val noSecrets = SecretPatterns.redact(raw)
            return if (PiiFirewall.isLikelySensitive(noSecrets)) {
                "<sensitive:${noSecrets.length}c>"
            } else {
                PiiFirewall.scrub(noSecrets)
            }
        }
    }
}

@Serializable
data class VoiceStateTransitionRecord(
    val timestampMs: Long = System.currentTimeMillis(),
    val sessionId: String = "",
    val turnSeq: Long = 0L,
    val previousState: String,
    val currentState: String,
    val reason: String,
    val micStatus: String = "",
    val vadResult: String = "",
    val echoDetected: Boolean = false,
    val bargeInDecision: String = "",
    val responseId: String = "",
    val ttsStatus: String = "",
    val unexpectedExit: Boolean = false,
)

/**
 * Process-wide ring buffer + optional JSONL persistence for [ZaraDiagnosticTrace] & voice state transitions.
 * Active capture metadata can still be constructed safely; verbose disk writing happens ONLY when
 * [DeveloperModeStore] is enabled so user privacy and storage stay clean.
 */
object ZaraDiagnosticTracer {

    private const val TAG = "ZaraVoiceTrace"
    private const val MAX_RING_ENTRIES = 60
    private const val MAX_TRANSITION_ENTRIES = 120

    private val json = Json { encodeDefaults = true }
    private val lock = Any()
    private val ring = ArrayDeque<ZaraDiagnosticTrace>(MAX_RING_ENTRIES + 4)
    private val transitions = ArrayDeque<VoiceStateTransitionRecord>(MAX_TRANSITION_ENTRIES + 4)

    @Volatile
    private var liveCaptureStatus: String = "idle"
    @Volatile
    private var liveAudioDurationMs: Long = 0L
    @Volatile
    private var liveAudioFormat: String = "16kHz_mono_pcm16"
    @Volatile
    private var livePartialTranscript: String = ""
    @Volatile
    private var liveSttLatencyMs: Long = 0L
    @Volatile
    private var liveTtsStatus: String = "idle"

    fun noteAudioCapture(status: String, durationMs: Long = 0L, format: String = "16kHz_mono_pcm16", sttLatencyMs: Long = 0L) {
        liveCaptureStatus = status
        liveAudioDurationMs = durationMs.coerceAtLeast(0L)
        liveAudioFormat = format
        if (sttLatencyMs > 0L) liveSttLatencyMs = sttLatencyMs
    }

    fun notePartialTranscript(partial: String) {
        livePartialTranscript = partial
    }

    fun noteTtsStatus(status: String) {
        liveTtsStatus = status
    }

    fun snapshotAudioCapture(): AudioTelemetrySnapshot = AudioTelemetrySnapshot(
        captureStatus = liveCaptureStatus,
        audioDurationMs = liveAudioDurationMs,
        audioFormat = liveAudioFormat,
        asrPartial = livePartialTranscript,
        sttLatencyMs = liveSttLatencyMs,
        ttsStatus = liveTtsStatus,
    )

    data class AudioTelemetrySnapshot(
        val captureStatus: String,
        val audioDurationMs: Long,
        val audioFormat: String,
        val asrPartial: String,
        val sttLatencyMs: Long,
        val ttsStatus: String,
    )

    fun record(context: Context?, trace: ZaraDiagnosticTrace) {
        val safe = trace.redacted()
        synchronized(lock) {
            ring.addLast(safe)
            while (ring.size > MAX_RING_ENTRIES) ring.removeFirst()
        }
        val devEnabled = if (context != null) {
            runCatching {
                DeveloperModeStore.hydrate(context)
                DeveloperModeStore.enabled.value
            }.getOrDefault(false)
        } else {
            false
        }

        if (devEnabled && context != null) {
            runCatching {
                val dir = File(context.filesDir, "agentcore/traces").apply { mkdirs() }
                val outFile = File(dir, "voice-${LocalDate.now()}.jsonl")
                outFile.appendText(json.encodeToString(safe) + "\n")
            }
            Log.d(
                TAG,
                "turn=${safe.turnId.take(8)} lang=${safe.detectedLanguage} intent=${safe.detectedIntent} " +
                    "plan=${safe.multiTaskPlan} status=${safe.responseStatus} totalMs=${safe.totalLatencyMs} " +
                    "sttMs=${safe.sttLatencyMs} nluMs=${safe.nluLatencyMs} execMs=${safe.executionLatencyMs}",
            )
        }
    }

    fun recordStateTransition(context: Context?, event: VoiceStateTransitionRecord) {
        val safeReason = ZaraDiagnosticTrace.scrubText(event.reason)
        val safe = event.copy(reason = safeReason)
        synchronized(lock) {
            transitions.addLast(safe)
            while (transitions.size > MAX_TRANSITION_ENTRIES) transitions.removeFirst()
        }
        val devEnabled = if (context != null) {
            runCatching {
                DeveloperModeStore.hydrate(context)
                DeveloperModeStore.enabled.value
            }.getOrDefault(false)
        } else {
            false
        }
        if (devEnabled || safe.unexpectedExit) {
            Log.w(
                TAG,
                "STATE ${safe.previousState} -> ${safe.currentState} reason=${safe.reason} " +
                    "session=${safe.sessionId.take(8)} turn=${safe.turnSeq} echo=${safe.echoDetected} " +
                    "bargeIn=${safe.bargeInDecision} tts=${safe.ttsStatus} unexpected=${safe.unexpectedExit}",
            )
            if (devEnabled && context != null) {
                runCatching {
                    val dir = File(context.filesDir, "agentcore/traces").apply { mkdirs() }
                    File(dir, "voice-states-${LocalDate.now()}.jsonl")
                        .appendText(json.encodeToString(safe) + "\n")
                }
            }
        }
    }

    fun recentTransitions(limit: Int = 40): List<VoiceStateTransitionRecord> = synchronized(lock) {
        transitions.toList().takeLast(limit)
    }

    fun recent(limit: Int = 20): List<ZaraDiagnosticTrace> = synchronized(lock) {
        ring.toList().takeLast(limit)
    }

    fun clearForTest() = synchronized(lock) {
        ring.clear()
        transitions.clear()
        liveCaptureStatus = "idle"
        liveAudioDurationMs = 0L
        liveAudioFormat = "16kHz_mono_pcm16"
        livePartialTranscript = ""
        liveSttLatencyMs = 0L
        liveTtsStatus = "idle"
    }
}
