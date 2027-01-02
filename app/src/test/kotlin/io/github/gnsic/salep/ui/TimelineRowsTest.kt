// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Placement
import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimelineRowsTest {
    private fun track(id: Long, kind: TrackKind, clips: Int = 1) =
        Track(id, kind, 100, List(clips) { Clip(id * 100 + it, 1, it * 10L, 10, 0, Placement.middle(fills = false)) })

    private fun rows(vararg tracks: Track) = TimelineRows(tracks.toList(), low = 48f, tall = 56f, gap = 4f, mostVisible = 176f)

    private val many = rows(
        track(5, TrackKind.AUDIO), track(1, TrackKind.VIDEO), track(2, TrackKind.IMAGE), track(3, TrackKind.VIDEO), track(4, TrackKind.TEXT),
    )

    @Test
    fun theHighestLayerIsTheFirstRow() {
        assertEquals(listOf(4L, 3L, 2L, 1L, 5L), many.all.map { it.track.id })
        assertEquals(listOf(0f, 52f, 112f, 164f, 224f), many.all.map { it.top })
        assertEquals(listOf(48f, 56f, 48f, 56f, 48f), many.all.map { it.height })
        assertEquals(272f - 176f, many.mostScroll)
    }

    /** With one layer, everything is where it always was. */
    @Test
    fun oneLayerFillsTheTimeline() {
        val one = rows(track(1, TrackKind.VIDEO))
        assertEquals(56f to 0f, one.visibleHeight to one.mostScroll)
        for (y in listOf(-100f, 20f, 300f)) assertEquals(1L, one.nearest(y)?.track?.id)
    }

    @Test
    fun emptyLayersHaveNoRow() {
        val rows = rows(track(1, TrackKind.VIDEO, clips = 0), track(2, TrackKind.TEXT))
        assertEquals(listOf(2L), rows.all.map { it.track.id })
        assertNull(rows().nearest(0f))
    }

    @Test
    fun aTouchGoesToTheNearestRow() {
        assertEquals(listOf(4L, 4L, 3L, 1L, 5L), listOf(-10f, 49f, 51f, 200f, 999f).map { many.nearest(it)?.track?.id })
    }

    @Test
    fun aRowScrollsIntoViewByTheShortestWay() {
        assertEquals("it is visible already", 20f, many.reveal(3, scroll = 20f))
        assertEquals("up to its top", 0f, many.reveal(4, scroll = 60f))
        assertEquals("down to its bottom", 272f - 176f, many.reveal(5, scroll = 0f))
        assertEquals("a row that is gone", 20f, many.reveal(9, scroll = 20f))
        assertEquals("never further than the end", 96f, many.reveal(5, scroll = 500f))
    }
}
