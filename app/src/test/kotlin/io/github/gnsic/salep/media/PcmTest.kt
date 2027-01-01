// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PcmTest {
    private fun buffer(bytes: Int, fill: ByteBuffer.() -> Unit): ByteBuffer =
        ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).apply(fill).apply { rewind() }

    private fun stereo(pcm: Pcm, from: ByteBuffer, skip: Int = 0): FloatArray {
        val count = pcm.samplesIn(from.remaining()) - skip
        return FloatArray(count * 2).also { pcm.toStereo(from, skip, count, it, 0) }
    }

    @Test
    fun everyEncodingIsRead() {
        val expected = floatArrayOf(0.5f, -1f)
        val half = listOf(0x40000000, Int.MIN_VALUE)
        fun check(encoding: Int, from: ByteBuffer) = assertArrayEquals(expected, stereo(Pcm(encoding, 2), from), 0f)
        check(AudioFormat.ENCODING_PCM_16BIT, buffer(4) { half.forEach { putShort((it shr 16).toShort()) } })
        check(AudioFormat.ENCODING_PCM_32BIT, buffer(8) { half.forEach { putInt(it) } })
        check(AudioFormat.ENCODING_PCM_FLOAT, buffer(8) { expected.forEach { putFloat(it) } })
        check(
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            buffer(6) { half.forEach { value -> for (shift in listOf(8, 16, 24)) put((value shr shift).toByte()) } },
        )
        assertThrows(VideoException::class.java) { Pcm(AudioFormat.ENCODING_PCM_8BIT, 2) }
    }

    @Test
    fun monoIsOnBothSides() {
        val from = buffer(6) { listOf(1, 2, 3).forEach { putShort((it * 4_096).toShort()) } }
        assertArrayEquals(floatArrayOf(0.25f, 0.25f, 0.375f, 0.375f), stereo(Pcm(AudioFormat.ENCODING_PCM_16BIT, 1), from, 1), 0f)
    }

    /** Each channel alone, as left and right. */
    private fun sides(channels: Int): List<String> = (0 until channels).map { loud ->
        val from = buffer(channels * 4) { repeat(channels) { putFloat(if (it == loud) 1f else 0f) } }
        val (left, right) = stereo(Pcm(AudioFormat.ENCODING_PCM_FLOAT, channels), from).toList()
        when {
            left > 0 && right > 0 -> "both"
            left > 0 -> "left"
            right > 0 -> "right"
            else -> "none"
        }
    }

    @Test
    fun surroundKeepsItsSides() {
        val (left, right, both, none) = listOf("left", "right", "both", "none")
        assertEquals(listOf(left, right, both), sides(3))
        assertEquals(listOf(left, right, left, right), sides(4))
        assertEquals(listOf(left, right, both, left, right), sides(5))
        assertEquals(listOf(left, right, both, none, left, right), sides(6))
        assertEquals(listOf(left, right, both, none, left, right, left, right), sides(8))
    }

    @Test
    fun surroundIsNeverTooLoud() {
        for (channels in 1..8) {
            val from = buffer(channels * 4) { repeat(channels) { putFloat(1f) } }
            val loud = stereo(Pcm(AudioFormat.ENCODING_PCM_FLOAT, channels), from)
            assertEquals("$channels channels", 1f, loud.max(), 1e-5f)
        }
    }
}
