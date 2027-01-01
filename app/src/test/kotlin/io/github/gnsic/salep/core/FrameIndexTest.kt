// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameIndexTest {
    /** In file order. The frames at 20 and 50 need the group before their keyframe (30 and 60). */
    private val index = FrameIndex(
        times = longArrayOf(0, 10, 30, 20, 40, 60, 50, 70, 80, 90),
        keyTimes = longArrayOf(0, 30, 60, 80),
    )

    @Test
    fun findsTheKeyframeBeforeATime() {
        val expected = mapOf(-5L to 0L, 0L to 0L, 29L to 0L, 30L to 30L, 59L to 30L, 60L to 60L, 80L to 80L, 99L to 80L)
        assertEquals(expected, expected.mapValues { (time, _) -> index.keyframeFor(time) })
    }

    @Test
    fun findsTheClosedKeyframeBeforeATime() {
        val expected = mapOf(-5L to 0L, 0L to 0L, 30L to 0L, 50L to 0L, 60L to 0L, 79L to 0L, 80L to 80L, 90L to 80L)
        assertEquals(expected, expected.mapValues { (time, _) -> index.closedKeyframeFor(time) })
    }

    @Test
    fun comesBackFromBytes() {
        val again = FrameIndex.read(index.toBytes().inputStream())
        assertArrayEquals(index.times, again.times)
        assertArrayEquals(index.keyTimes, again.keyTimes)
    }

    @Test
    fun damagedBytesAreRefused() {
        val good = index.toBytes()
        val bad = (0 until good.size).map { good.copyOf(it) } + good.copyOf(good.size + 1) +
            // Another version, and a count that is too large to be true.
            good.clone().also { it[3] = 2 } + good.clone().also { it[4] = 0x7F } + good.clone().also { it[4] = -1 }
        for (bytes in bad) {
            assertThrows(IOException::class.java) { FrameIndex.read(bytes.inputStream()) }
        }
    }
}
