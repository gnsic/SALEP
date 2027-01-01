// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResamplerTest {
    private fun tone(hertz: Double, rate: Int, seconds: Double, volume: Double = 0.5) =
        FloatArray((rate * seconds).toInt() * 2) { (volume * sin(2 * PI * hertz * (it / 2) / rate)).toFloat() }

    private fun run(rate: Int, input: FloatArray, position: Long, count: Int): ShortArray =
        ShortArray(count * 2).also { Resampler(rate).run(input, 0, input.size / 2, position, count, it, 0) }

    @Test
    fun soundAt48kHzComesBackExactly() {
        val input = FloatArray(65_536 * 2) { ((it / 2) - 32_768) / 32_768f }
        val out = run(48_000, input, 0, 65_536)
        assertArrayEquals(ShortArray(65_536 * 2) { ((it / 2) - 32_768).toShort() }, out)
    }

    /** Every moment of the sound has to stay where it is, to much less than one sample. */
    @Test
    fun tonesKeepTheirPitchTimeAndVolume() {
        for (rate in listOf(8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 88_200, 96_000, 192_000)) {
            val hertz = minOf(rate, 48_000) * 0.4
            val out = run(rate, tone(hertz, rate, 0.2), 2_400, 4_800)
            var (wrong, loud) = 0.0 to 0.0
            for (n in 0 until 4_800) {
                val expected = 0.5 * sin(2 * PI * hertz * (n + 2_400) / 48_000)
                wrong += (out[n * 2] / 32_768.0 - expected).let { it * it }
                loud += expected * expected
            }
            val noise = 10 * log10(wrong / loud)
            println("$rate Hz: noise at ${"%.1f".format(noise)} dB")
            assertTrue("$rate Hz: $noise dB", noise < -70)
        }
    }

    @Test
    fun whatIsTooHighIsRemoved() {
        val out = run(96_000, tone(30_000.0, 96_000, 0.2), 2_400, 4_800)
        val volume = sqrt(out.sumOf { it / 32_768.0 * it / 32_768.0 } / out.size)
        assertTrue("$volume", volume < 0.0001)
    }

    /** This is what makes cuts seamless. */
    @Test
    fun piecesAreTheSameAsTheWhole() {
        val rate = 44_100
        val input = tone(3_000.0, rate, 0.5)
        val whole = run(rate, input, -50, 20_000)
        val resampler = Resampler(rate)
        val pieces = ShortArray(whole.size)
        var (at, length) = 0 to 1
        while (at < 20_000) {
            val count = minOf(length, 20_000 - at)
            val position = at - 50L
            // Only what this piece needs, as if playback had started here.
            val first = resampler.firstInput(position).coerceAtLeast(0)
            val end = resampler.endInput(position + count - 1).coerceAtMost(input.size / 2L)
            val part = input.copyOfRange(first.toInt() * 2, maxOf(end, first).toInt() * 2)
            resampler.run(part, first, part.size / 2, position, count, pieces, at)
            at += count
            length = length * 3 % 1_601 + 1
        }
        assertArrayEquals(whole, pieces)
    }

    @Test
    fun outsideTheSoundIsSilence() {
        val input = FloatArray(2_000) { 1f }
        assertArrayEquals(ShortArray(200), run(44_100, input, -1_000, 100))
        assertArrayEquals(ShortArray(200), run(44_100, input, 2_000, 100))
        assertTrue(run(44_100, input, 500, 100).all { abs(it - 32_767) <= 1 })
        assertEquals(0, run(48_000, input, -1, 2)[0].toInt())
        assertEquals(32_767, run(48_000, input, -1, 2)[2].toInt())
    }
}
