// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import io.github.gnsic.salep.core.Timebase
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Turns screen pixels into frame numbers and back. That is all it does; Rust decides the rest.
 *
 * [center] is the frame in the middle of the screen, where the playhead is. It is only between two
 * frames while something moves.
 */
class TimelineView(center: Double = 0.0, pixelsPerFrame: Float = 0f) {
    var center by mutableDoubleStateOf(center)

    /** How wide one frame is. It is 0 until [fit] has been called. */
    var pixelsPerFrame by mutableFloatStateOf(pixelsPerFrame)
        private set

    var width by mutableIntStateOf(0)

    /** How far the rows have moved up, in pixels. There may be fewer rows by now. */
    var scroll by mutableFloatStateOf(0f)

    /** The frame rate that [center] and [pixelsPerFrame] count in. */
    private var timebase: Timebase? = null

    /** Where a frame starts on the screen. */
    fun xOf(frame: Long): Float = (width / 2f + (frame - center) * pixelsPerFrame).toFloat()

    /** The frame that [x] is in. */
    fun frameAt(x: Float): Long = floor(positionAt(x)).toLong()

    /** The frame whose start is nearest to [x]. */
    fun nearestFrame(x: Float): Long = positionAt(x).roundToLong()

    /** The number of whole frames in a distance. */
    fun framesIn(pixels: Float): Long = (pixels / pixelsPerFrame).toLong()

    /** The number of frames that are at least as wide as [pixels]. */
    fun framesToCover(pixels: Float): Long = maxOf(ceil(pixels / pixelsPerFrame).toLong(), 1)

    fun scrollBy(pixels: Float) {
        center += pixels / pixelsPerFrame
    }

    /** Shows [length] frames after the playhead, with room for a handle. */
    fun fit(length: Long, widestFrame: Float) {
        pixelsPerFrame = minOf(fitting(length), widestFrame)
    }

    /** Call this when the frame rate may have changed. Everything stays at its place on the screen. */
    fun countIn(new: Timebase, widestFrame: Float) {
        val old = timebase
        timebase = new
        if (old == null || old == new) return
        val newFrames = new.num.toDouble() * old.den / (new.den.toDouble() * old.num)
        center *= newFrames
        pixelsPerFrame = minOf((pixelsPerFrame / newFrames).toFloat(), widestFrame)
    }

    /** Makes frames [factor] times as wide, from twice the project on screen to one thumbnail per frame. */
    fun zoomBy(factor: Float, length: Long, widestFrame: Float) {
        val narrowest = minOf(fitting(length) / 2, widestFrame)
        pixelsPerFrame = (pixelsPerFrame * factor).coerceIn(narrowest, widestFrame)
    }

    private fun fitting(length: Long): Float = width * FITTED_SHARE / maxOf(length, 1)

    private fun positionAt(x: Float): Double = center + (x - width / 2f) / pixelsPerFrame

    companion object {
        private const val FITTED_SHARE = 0.35f

        val Saver = Saver<TimelineView, List<Number>>(
            save = { listOf(it.center, it.pixelsPerFrame, it.scroll) },
            restore = { saved -> TimelineView(saved[0].toDouble(), saved[1].toFloat()).apply { scroll = saved[2].toFloat() } },
        )
    }
}
