/*
 *
 * ******************************************************************
 * *  *  * WavAudioRecorderHeaderTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure JVM tests validating the 44-byte RIFF/WAVE header produced by [WavAudioRecorder]. */
class WavAudioRecorderHeaderTest {

    @Test
    fun wrapPcm16MonoAsWav_writesValid16kHzMonoHeaderAndPayload() {
        val pcm = byteArrayOf(0x10, 0x00, 0x20, 0x00, 0x30, 0x00, 0x40, 0x00)
        val wav = WavAudioRecorder.wrapPcm16MonoAsWav(pcm)

        assertEquals(44 + pcm.size, wav.size)
        val h = ByteBuffer.wrap(wav, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", ascii(h, 0, 4))
        assertEquals(36 + pcm.size, h.getInt(4))
        assertEquals("WAVE", ascii(h, 8, 4))
        assertEquals("fmt ", ascii(h, 12, 4))
        assertEquals(16, h.getInt(16))
        assertEquals(1, h.getShort(20).toInt())
        assertEquals(1, h.getShort(22).toInt())
        assertEquals(16_000, h.getInt(24))
        assertEquals(32_000, h.getInt(28))
        assertEquals(2, h.getShort(32).toInt())
        assertEquals(16, h.getShort(34).toInt())
        assertEquals("data", ascii(h, 36, 4))
        assertEquals(pcm.size, h.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun wrapPcm16MonoAsWav_withEmptyPcm_writesValid44ByteHeader() {
        val wav = WavAudioRecorder.wrapPcm16MonoAsWav(ByteArray(0))
        assertEquals(44, wav.size)
        val h = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", ascii(h, 0, 4))
        assertEquals(36, h.getInt(4))
        assertEquals(0, h.getInt(40))
    }

    private fun ascii(buffer: ByteBuffer, offset: Int, length: Int): String {
        val bytes = ByteArray(length)
        for (i in 0 until length) bytes[i] = buffer.get(offset + i)
        return String(bytes, StandardCharsets.US_ASCII)
    }
}
