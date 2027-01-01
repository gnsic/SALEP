// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns stereo sound at [rate] samples per second into 48 kHz.
 *
 * Every output sample is worked out from its own position alone, never from the one before. So
 * the result is the same wherever playback starts, and however it is cut into pieces.
 */
class Resampler(val rate: Int) {
    /** Output sample n is at input position n * [step] / [phases]. */
    private val step: Int
    private val phases: Int

    /** How many input samples are needed before and after a position. */
    private val before: Int
    private val after: Int

    /** For each phase, the share of every input sample around the position. */
    private val shares: FloatArray
    private val taps get() = before + 1 + after

    init {
        require(rate > 0) { "Rate $rate" }
        val common = gcd(rate, OUTPUT_RATE)
        step = rate / common
        phases = OUTPUT_RATE / common
        if (rate == OUTPUT_RATE) {
            before = 0
            after = 0
            shares = floatArrayOf(1f)
        } else {
            // What is too high for the lower of the two rates would come back as a false tone.
            val cutoff = ROLL_OFF * min(1.0, phases.toDouble() / step)
            val reach = ceil(ZERO_CROSSINGS / min(1.0, phases.toDouble() / step)).toInt()
            before = reach - 1
            after = reach
            shares = FloatArray(phases * taps)
            for (phase in 0 until phases) fillPhase(phase, cutoff, reach)
        }
    }

    private fun fillPhase(phase: Int, cutoff: Double, reach: Int) {
        val values = DoubleArray(taps) { tap ->
            val distance = tap - before - phase.toDouble() / phases
            val x = PI * distance * cutoff
            val wave = if (x == 0.0) 1.0 else sin(x) / x
            val edge = distance / reach
            wave * bessel(WINDOW * sqrt(max(0.0, 1 - edge * edge)))
        }
        // So that a constant level stays exactly as loud in every phase.
        val sum = values.sum()
        for (tap in 0 until taps) shares[phase * taps + tap] = (values[tap] / sum).toFloat()
    }

    /** The first input sample that output sample [position] needs. */
    fun firstInput(position: Long): Long = Math.floorDiv(position * step, phases.toLong()) - before

    /** The input sample after the last one that output sample [position] needs. */
    fun endInput(position: Long): Long = Math.floorDiv(position * step, phases.toLong()) + after + 1

    /**
     * Writes [count] output samples from [position] on into [out], from its sample [at] on.
     *
     * [input] holds [size] input samples from position [first] on. All others are silent. Both
     * arrays have a left and a right value for each sample.
     */
    fun run(input: FloatArray, first: Long, size: Int, position: Long, count: Int, out: ShortArray, at: Int) {
        for (n in 0 until count) {
            val exact = (position + n) * step
            val share = Math.floorMod(exact, phases.toLong()).toInt() * taps
            val start = Math.floorDiv(exact, phases.toLong()) - before - first
            var left = 0f
            var right = 0f
            val from = max(0, -start).toInt()
            val to = min(taps.toLong(), size - start).toInt()
            for (tap in from until to) {
                val sample = (start + tap).toInt() * 2
                left += input[sample] * shares[share + tap]
                right += input[sample + 1] * shares[share + tap]
            }
            out[(at + n) * 2] = toShort(left)
            out[(at + n) * 2 + 1] = toShort(right)
        }
    }

    companion object {
        const val OUTPUT_RATE = 48_000

        /** More crossings make the filter steeper. This keeps up to 19.5 kHz of 44.1 kHz sound. */
        private const val ZERO_CROSSINGS = 48
        private const val ROLL_OFF = 0.945

        /** The shape of a Kaiser window that keeps false tones 80 dB down. */
        private const val WINDOW = 8.0

        /** Full scale is 1, so a 16-bit sample comes back exactly as it was. */
        private fun toShort(value: Float): Short =
            Math.round(value * 32_768f).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        /** The modified Bessel function of order zero. */
        private fun bessel(x: Double): Double {
            var (sum, term, k) = Triple(1.0, 1.0, 1)
            while (term > sum * 1e-12) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
                k++
            }
            return sum
        }
    }
}
