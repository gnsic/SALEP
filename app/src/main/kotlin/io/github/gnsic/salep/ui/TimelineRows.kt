// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind

/**
 * Where the layers are on the timeline: the highest one first, and sound below all pictures.
 *
 * Rows with video are [tall], because they have thumbnails, and all others are [low]. Between two
 * rows is a [gap]. If all of them need more than [mostVisible], they scroll. All sizes are in pixels,
 * and a layer without clips has no row.
 */
class TimelineRows(tracks: List<Track>, low: Float, tall: Float, gap: Float, mostVisible: Float) {
    /** [top] is where it starts before anything has scrolled. */
    class Row(val track: Track, val top: Float, val height: Float) {
        val bottom: Float get() = top + height
    }

    val all: List<Row> = buildList {
        var top = 0f
        for (track in tracks.asReversed().filter { it.clips.isNotEmpty() }) {
            val height = if (track.kind == TrackKind.VIDEO) tall else low
            add(Row(track, top, height))
            top += height + gap
        }
    }

    private val height = all.lastOrNull()?.bottom ?: 0f
    val visibleHeight: Float = minOf(height, mostVisible)

    /** How far they can scroll. */
    val mostScroll: Float = height - visibleHeight

    /** The row at [y], or the next one to it. */
    fun nearest(y: Float): Row? = all.minByOrNull { maxOf(it.top - y, y - it.bottom, 0f) }

    fun rowOf(clip: Long?): Row? = all.firstOrNull { row -> row.track.clips.any { it.id == clip } }

    /** How far to scroll so that the row of [track] is visible. It is [scroll] if it already is. */
    fun reveal(track: Long?, scroll: Float): Float {
        val now = scroll.coerceIn(0f, mostScroll)
        val row = all.firstOrNull { it.track.id == track } ?: return now
        return now.coerceIn(maxOf(row.bottom - visibleHeight, 0f), maxOf(row.top, row.bottom - visibleHeight)).coerceIn(0f, mostScroll)
    }
}
