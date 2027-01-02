// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.opengl.GLES30
import io.github.gnsic.salep.core.Canvas
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The pixels of the canvas, and where the clip's picture is on it: centred, [width] by [height]. */
class Picture(
    private val pixels: ByteBuffer,
    private val canvas: Canvas,
    private val width: Double,
    private val height: Double,
) {
    /** Red, green and blue at a place from the top left. */
    private fun color(x: Double, y: Double): List<Int> {
        val at = ((canvas.height - 1 - y.toInt()) * canvas.width + x.toInt()) * 4
        return (0..2).map { pixels.get(at + it).toInt() and 0xFF }
    }

    private fun cell(column: Int, row: Int, inX: Double = 0.5, inY: Double = 0.5): List<Int> = color(
        ((canvas.width - width) / 2 + (column + inX) * width / 8).coerceIn(0.0, canvas.width - 1.0),
        ((canvas.height - height) / 2 + (row + inY) * height / 5).coerceIn(0.0, canvas.height - 1.0),
    )

    private fun visible(column: Int): Boolean =
        (canvas.width - width) / 2 + (column + 0.5) * width / 8 in 0.0..canvas.width - 1.0

    /**
     * The number in the picture, or [UNREADABLE] if it does not match its check.
     * When the canvas cuts bits off, they are read as they are in frame 5: 00000101.
     */
    fun number(): Int = (0..7).sumOf { column ->
        if (!visible(column)) return@sumOf if (column == 5 || column == 7) 1 shl (7 - column) else 0
        val bit = cell(column, 1)[1] > 120
        if (bit == cell(column, 3)[1] > 120) return UNREADABLE
        if (bit) 1 shl (7 - column) else 0
    }

    fun checkCorners(name: String) {
        val corners = mapOf((0 to 0) to "red", (7 to 0) to "green", (0 to 4) to "blue", (7 to 4) to "yellow")
        for ((cell, color) in corners) {
            if (!visible(cell.first)) continue
            if ((canvas.height - height) / 2 + (cell.second + 0.5) * height / 5 !in 0.0..canvas.height - 1.0) continue
            val (red, green, blue) = cell(cell.first, cell.second).map { it > 110 }
            val seen = when {
                red && green && !blue -> "yellow"
                red && !green && !blue -> "red"
                !red && green && !blue -> "green"
                !red && !green && blue -> "blue"
                else -> "${cell(cell.first, cell.second)}"
            }
            assertEquals("$name, corner $cell", color, seen)
        }
    }

    /** The picture reaches exactly to its edges, and everything outside is black. */
    fun checkSurroundings(name: String) {
        val left = (canvas.width - width) / 2
        val top = (canvas.height - height) / 2
        val (middleX, middleY) = canvas.width / 2.0 to canvas.height / 2.0
        if (left >= 4) {
            for (x in listOf(left - 3, left + width + 2)) assertTrue("$name, bar at $x", color(x, middleY).max() < 20)
            for (x in listOf(left + 2, left + width - 3)) assertTrue("$name, edge $x", color(x, middleY).min() > 60)
        }
        if (top >= 4) {
            for (y in listOf(top - 3, top + height + 2)) assertTrue("$name, bar at $y", color(middleX, y).max() < 20)
            for (y in listOf(top + 2, top + height - 3)) assertTrue("$name, edge $y", color(middleX, y).min() > 60)
        }
    }

    fun isBlack(tolerance: Int = 0): Boolean = (0 until canvas.width * canvas.height).all { pixel ->
        (0..2).all { pixels.get(pixel * 4 + it).toInt() and 0xFF <= tolerance }
    }

    /** The colour in the middle of every cell, row by row. */
    fun cells(): List<List<Int>> = (0..4).flatMap { row -> (0..7).map { column -> cell(column, row) } }

    /** The average colour of every 40 by 36 pixels. Makes no object for a pixel, because there are many. */
    fun blocks(): List<List<Int>> = (0 until canvas.height / 36).flatMap { row ->
        (0 until canvas.width / 40).map { column ->
            val sums = IntArray(3)
            for (y in row * 36 until (row + 1) * 36) {
                val line = (canvas.height - 1 - y) * canvas.width
                for (x in column * 40 until (column + 1) * 40) {
                    for (channel in 0..2) sums[channel] += pixels.get((line + x) * 4 + channel).toInt() and 0xFF
                }
            }
            sums.map { it / (40 * 36) }
        }
    }

    companion object {
        const val UNREADABLE = -1

        fun read(
            renderer: FrameRenderer,
            canvas: Canvas,
            width: Double = canvas.width.toDouble(),
            height: Double = canvas.height.toDouble(),
        ): Picture {
            val pixels = ByteBuffer.allocateDirect(canvas.width * canvas.height * 4)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, renderer.canvas.framebuffer)
            GLES30.glReadPixels(0, 0, canvas.width, canvas.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())
            return Picture(pixels, canvas, width, height)
        }
    }
}
