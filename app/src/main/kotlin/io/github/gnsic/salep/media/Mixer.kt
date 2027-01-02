// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

/**
 * Adds the sounds of several layers, each with its own volume.
 *
 * It counts in whole numbers, and only rounds and limits the finished sum. So one sound at 100% comes
 * out exactly as it went in, and the order of the layers makes no difference.
 */
class Mixer {
    /** Left and right in turns, in 1/100 of a 16-bit step. Sixteen layers at 200% are far from too much. */
    private var sums = IntArray(4096)

    /** Starts [count] samples of silence. */
    fun begin(count: Int) {
        if (sums.size < count * 2) sums = IntArray(count * 2)
        sums.fill(0, 0, count * 2)
    }

    /** Adds the first [count] samples of [sound] at [volume] percent, from sample [at] on. */
    fun add(sound: ShortArray, at: Int, count: Int, volume: Int) {
        for (n in 0 until count * 2) sums[at * 2 + n] += sound[n] * volume
    }

    /** Writes the first [count] samples of the sum. */
    fun finish(out: ShortArray, count: Int) {
        for (n in 0 until count * 2) {
            val value = Math.floorDiv(sums[n] + FULL / 2, FULL)
            out[n] = value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private companion object {
        const val FULL = 100
    }
}
