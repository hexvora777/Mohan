package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioTranscriberTest {

    @Test
    fun `pcm16ToWav writes valid 44-byte RIFF WAVE PCM header`() {
        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val wav = AudioTranscriber.pcm16ToWav(pcm, sampleRate = 16_000)

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val header = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals(1.toShort(), header.getShort(20)) // PCM format
        assertEquals(1.toShort(), header.getShort(22)) // Mono
        assertEquals(16_000, header.getInt(24))
        assertEquals(pcm.size, header.getInt(40))
        assertTrue(wav.copyOfRange(44, wav.size).contentEquals(pcm))
    }

    @Test
    fun `parseHeyZaraResponse accepts Hey Zara with or without command and rejects other phrases`() {
        val bare = AudioTranscriber.parseHeyZaraResponse("HEY_ZARA|")
        assertNotNull(bare)
        assertNull(bare!!.trailingCommand)

        val withCmd = AudioTranscriber.parseHeyZaraResponse("HEY_ZARA|Amma ku call pannu")
        assertNotNull(withCmd)
        assertEquals("Amma ku call pannu", withCmd!!.trailingCommand)

        val directTranscript = AudioTranscriber.parseHeyZaraResponse("Hey Zara போன் பண்ணு")
        assertNotNull(directTranscript)
        assertEquals("போன் பண்ணு", directTranscript!!.trailingCommand)

        assertNull(AudioTranscriber.parseHeyZaraResponse("NO"))
        assertNull(AudioTranscriber.parseHeyZaraResponse("Zara"))
        assertNull(AudioTranscriber.parseHeyZaraResponse("Okay Zara"))
        assertNull(AudioTranscriber.parseHeyZaraResponse("Hey AURA"))
    }
}
