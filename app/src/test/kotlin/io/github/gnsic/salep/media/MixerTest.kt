// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class MixerTest {
    private val mixer = Mixer()

    private fun mix(count: Int, vararg sounds: Triple<ShortArray, Int, Int>): ShortArray {
        mixer.begin(count)
        for ((samples, at, volume) in sounds) mixer.add(samples, at, samples.size / 2, volume)
        return ShortArray(count * 2).also { mixer.finish(it, count) }
    }

    private fun shorts(vararg values: Int) = ShortArray(values.size) { values[it].toShort() }

    @Test
    fun oneSoundAtFullVolumeComesBackExactly() {
        val all = ShortArray(65_536) { (it - 32_768).toShort() }
        assertArrayEquals(all, mix(32_768, Triple(all, 0, 100)))
    }

    @Test
    fun soundsAreAddedWhereTheyAre() {
        val first = shorts(100, -200, 300, -400)
        val second = shorts(5, 6)
        // The second one starts a sample later.
        assertArrayEquals(shorts(100, -200, 305, -394, 0, 0), mix(3, Triple(first, 0, 100), Triple(second, 1, 100)))
        assertArrayEquals("nothing is left from before", ShortArray(6), mix(3))
    }

    @Test
    fun whatIsTooLoudIsLimitedOnceAtTheEnd() {
        val (loud, quiet) = shorts(30_000, -30_000) to shorts(-20_000, 20_000)
        assertArrayEquals(shorts(32_767, -32_768), mix(1, Triple(loud, 0, 100), Triple(loud, 0, 100)))
        // Together they fit, so the order does not matter.
        assertArrayEquals(shorts(20_000, -20_000), mix(1, Triple(loud, 0, 100), Triple(loud, 0, 100), Triple(quiet, 0, 200)))
    }

    @Test
    fun theVolumeIsRoundedOnce() {
        assertArrayEquals(shorts(150, -150), mix(1, Triple(shorts(100, -100), 0, 150)))
        assertArrayEquals(shorts(0, 0), mix(1, Triple(shorts(30_000, -30_000), 0, 0)))
        // Two halves of 1 are 1, not 2 and not 0.
        val one = Triple(shorts(1, 1), 0, 50)
        assertArrayEquals(shorts(1, 1), mix(1, one, one))
        // Sixteen layers at double volume do not overflow.
        val loudest = Triple(shorts(-32_768, 32_767), 0, 200)
        assertArrayEquals(shorts(-32_768, 32_767), mix(1, *Array(16) { loudest }))
    }
}
