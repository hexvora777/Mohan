package com.aura.aura_ui.zara

import com.aura.aura_ui.agent.voice.vad.EnergyScorer
import com.aura.aura_ui.agent.voice.vad.SegmenterConfig
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.agent.voice.vad.SpeechSegmenter
import com.aura.aura_ui.voice.MicStream
import com.aura.mcp.bridge.SystemIntentSpec
import com.aura.mcp.tools.SystemIntentPlanner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * End-to-end real-audio pipeline tests using synthesized 16 kHz mono 16-bit LE PCM buffers
 * passed through VAD segmentation, WAV encoding, STT energy/hallucination guards,
 * [VoiceIntelligenceEngine], [SystemIntentPlanner], and privacy-redacted [ZaraDiagnosticTracer].
 */
class RealAudioVoicePipelineTest {

    @After
    fun tearDown() {
        ZaraDiagnosticTracer.clearForTest()
        VoiceSessionContext.shared.clear()
    }

    @Test
    fun `two-clause speech with natural 640ms pause stays one intact utterance in SpeechSegmenter`() {
        // Synthesize realistic 16 kHz mono PCM:
        // 320 ms silence -> 800 ms speech 1 -> 640 ms pause -> 800 ms speech 2 -> 1120 ms silence
        val pcm = concatPcm(
            silencePcm(ms = 320),
            modulatedSpeechPcm(ms = 800, amplitude = 9_500, freqHz = 240.0),
            silencePcm(ms = 640),
            modulatedSpeechPcm(ms = 800, amplitude = 10_200, freqHz = 310.0),
            silencePcm(ms = 1_120),
        )

        // Feed in irregular 320-byte (10 ms) & 960-byte chunks just like Android AudioRecord
        val segmenter = SpeechSegmenter(
            scorer = EnergyScorer(threshold = 0.04f),
            config = SegmenterConfig(
                startThreshold = 0.50f,
                endThreshold = 0.34f,
                minSpeechMs = 96,
                silenceEndMs = 980,
            ),
        )
        val events = mutableListOf<SpeechEvent>()
        var offset = 0
        var toggle = false
        while (offset < pcm.size) {
            val step = if (toggle) 960 else 320
            toggle = !toggle
            val n = minOf(step, pcm.size - offset)
            val slice = pcm.copyOfRange(offset, offset + n)
            events += segmenter.acceptPcm(slice, n)
            offset += n
        }

        // Critical: mid-sentence 640ms pause MUST NOT split the utterance!
        assertEquals(listOf(SpeechEvent.SpeechStart, SpeechEvent.SpeechEnd), events)
    }

    @Test
    fun `ambient low-energy noise clip is rejected before cloud STT upload`() {
        val noisePcm = modulatedSpeechPcm(ms = 900, amplitude = 45, freqHz = 60.0)
        assertTrue(MicStream.level(noisePcm, noisePcm.size) < 0.005f)
        assertFalse(AudioTranscriber.hasAudibleSpeechEnergy(noisePcm))
    }

    @Test
    fun `audible speech PCM produces valid WAV, passes energy guard, and strips short hallucinations`() {
        val speechPcm = modulatedSpeechPcm(ms = 900, amplitude = 8_500, freqHz = 220.0)
        assertTrue(AudioTranscriber.hasAudibleSpeechEnergy(speechPcm))

        val wav = AudioTranscriber.pcm16ToWav(speechPcm, MicStream.RATE)
        assertEquals(44 + speechPcm.size, wav.size)
        val hdr = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(MicStream.RATE, hdr.getInt(24))
        assertEquals(speechPcm.size, hdr.getInt(40))

        // Short phantom Whisper outputs rejected, real Tanglish/Tamil commands preserved
        assertNull(AudioTranscriber.sanitizeSttOutput("Thank you.", durationMs = 900L))
        assertNull(AudioTranscriber.sanitizeSttOutput("நன்றி.", durationMs = 1_100L))
        assertEquals(
            "Thank you Zara.",
            AudioTranscriber.sanitizeSttOutput("Thank you Zara.", durationMs = 1_100L),
        )
        assertEquals(
            "YouTube open panni Anirudh songs search pannu.",
            AudioTranscriber.sanitizeSttOutput("YouTube open panni Anirudh songs search pannu.", durationMs = 2_400L),
        )
    }

    @Test
    fun `full simulated pipeline produces validated MCP SystemIntent and scrubs PII in trace`() {
        val pcm = modulatedSpeechPcm(ms = 1_400, amplitude = 9_000, freqHz = 260.0)
        val wav = AudioTranscriber.pcm16ToWav(pcm, MicStream.RATE)
        assertTrue(AudioTranscriber.hasAudibleSpeechEnergy(pcm))
        assertTrue(wav.size > 44)

        val transcript = "9876543210 number-ku OTP 482910 nu SMS anuppu"
        val understanding = VoiceIntelligenceEngine.analyze(
            originalTranscript = transcript,
            finalTranscript = transcript,
        )
        assertEquals(ZaraIntent.SMS_MESSAGE, understanding.intent)
        assertEquals("9876543210", understanding.phoneNumber)
        assertNotNull(understanding.messageContent)

        val plan = SystemIntentPlanner.plan(
            action = "compose_sms",
            args = mapOf(
                "phone_number" to understanding.phoneNumber,
                "body" to understanding.messageContent,
            ),
        )
        assertTrue(plan is SystemIntentPlanner.Outcome.Plan)
        val spec = (plan as SystemIntentPlanner.Outcome.Plan).spec
        assertTrue(spec is SystemIntentSpec.ComposeSms)

        ZaraDiagnosticTracer.noteAudioCapture("vad_end", durationMs = 1_400L, sttLatencyMs = 210L)
        ZaraDiagnosticTracer.record(
            context = null,
            trace = ZaraDiagnosticTrace(
                captureStatus = ZaraDiagnosticTracer.snapshotAudioCapture().captureStatus,
                audioDurationMs = 1_400L,
                audioFormat = "16kHz_mono_pcm16",
                asrPartial = "9876543210...",
                originalTranscript = understanding.originalTranscript,
                finalTranscript = understanding.finalTranscript,
                detectedLanguage = understanding.language.name,
                normalizedTranscript = understanding.normalizedText,
                aiInputSummary = understanding.normalizedText,
                detectedIntent = understanding.intent.name,
                extractedEntities = understanding.subTasks.first().entities.toDiagnosticMap(),
                multiTaskPlan = understanding.subTasks.map { "${it.order}:${it.action}" },
                providerModel = "native_zara",
                toolArguments = listOf("compose_sms(9876543210, OTP 482910)"),
                toolResult = "sms_composer_opened",
                responseStatus = "ok",
                ttsStatus = "completed",
                totalLatencyMs = 240L,
                sttLatencyMs = 210L,
                nluLatencyMs = 8L,
                executionLatencyMs = 22L,
            ),
        )

        val recorded = ZaraDiagnosticTracer.recent(1).single()
        assertEquals("SMS_MESSAGE", recorded.detectedIntent)
        // Sensitive phone / message / OTP MUST be redacted in trace
        assertFalse(recorded.originalTranscript.contains("9876543210"))
        assertFalse(recorded.originalTranscript.contains("482910"))
        assertFalse(recorded.toolArguments.joinToString().contains("9876543210"))
        assertTrue(recorded.extractedEntities["phone_number"]?.startsWith("<redacted:") == true)
        assertTrue(recorded.extractedEntities["message_content"]?.startsWith("<redacted:") == true)
    }

    private fun silencePcm(ms: Int): ByteArray {
        val samples = (MicStream.RATE * ms) / 1000
        return ByteArray(samples * 2)
    }

    private fun modulatedSpeechPcm(ms: Int, amplitude: Int, freqHz: Double): ByteArray {
        val samples = (MicStream.RATE * ms) / 1000
        val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            val s = (sin(2.0 * PI * freqHz * i / MicStream.RATE) * amplitude).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(s.toShort())
        }
        return buf.array()
    }

    private fun concatPcm(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }
}
