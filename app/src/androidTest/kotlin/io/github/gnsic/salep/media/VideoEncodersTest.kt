// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import io.github.gnsic.salep.core.Canvas
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEncodersTest {
    /** The encoder in the Android 10 emulator takes at most 1920×1088. */
    @Test
    fun landscapeEncodersAlsoExportPortrait() {
        for ((width, height) in listOf(1920 to 1080, 1080 to 1920, 1080 to 1080, 1080 to 1350)) {
            assertTrue("$width × $height", VideoEncoders.canEncode(Canvas(width, height)))
        }
        assertFalse(VideoEncoders.canEncode(Canvas(16_384, 16_384)))
    }
}
