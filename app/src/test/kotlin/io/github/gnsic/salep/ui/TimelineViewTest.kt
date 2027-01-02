// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import io.github.gnsic.salep.core.Timebase
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineViewTest {
    private fun view(timebase: Timebase) = TimelineView().apply {
        width = 1_000
        countIn(timebase, WIDEST)
        // 3.5 pixels for each frame.
        fit(100, WIDEST)
        center = 30.0
    }

    @Test
    fun nothingMovesWhenTheFrameRateChanges() {
        val view = view(Timebase.FPS_30)
        val (before, zero) = view.xOf(50) to view.xOf(0)
        view.countIn(Timebase.FPS_60, WIDEST)
        assertEquals(before, view.xOf(100), 0.01f)
        assertEquals(zero, view.xOf(0), 0.01f)
        // The same rate again changes nothing.
        view.countIn(Timebase.FPS_60, WIDEST)
        assertEquals(before, view.xOf(100), 0.01f)
        view.countIn(Timebase.FPS_30, WIDEST)
        assertEquals(before, view.xOf(50), 0.01f)
    }

    @Test
    fun aFrameNeverGetsWiderThanItsThumbnail() {
        val view = view(Timebase.FPS_60)
        view.zoomBy(100f, 100, WIDEST)
        assertEquals(WIDEST, view.pixelsPerFrame)
        view.countIn(Timebase.FPS_24, WIDEST)
        assertEquals(WIDEST, view.pixelsPerFrame)
    }

    private companion object {
        const val WIDEST = 100f
    }
}
