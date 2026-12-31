// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import io.github.gnsic.salep.core.Canvas
import org.junit.Assert.assertEquals
import org.junit.Test

class CanvasPresetsTest {
    private fun sizes(longestSide: Int) =
        canvasPresets { maxOf(it.width, it.height) <= longestSide }.map { it.canvas.width to it.canvas.height }

    @Test
    fun presetsAre1080WhereThePhoneCanExportIt() {
        assertEquals(listOf(1920 to 1080, 1080 to 1920, 1080 to 1080, 1080 to 1350), sizes(4096))
        // Each shape is decided on its own.
        assertEquals(listOf(1280 to 720, 720 to 1280, 1080 to 1080, 1080 to 1350), sizes(1808))
    }

    @Test
    fun theSmallestPresetIsAlwaysOffered() {
        assertEquals(listOf(1280 to 720, 720 to 1280, 720 to 720, 720 to 900), sizes(0))
    }
}
