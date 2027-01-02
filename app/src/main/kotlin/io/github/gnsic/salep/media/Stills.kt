// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as Paper
import android.graphics.Typeface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withScale
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Asset
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Text
import java.io.Closeable
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Draws images and texts, and keeps the ones that were drawn last as OpenGL textures.
 *
 * Making one takes a moment, but drawing it again makes no object. Use it on one thread that has an
 * [Egl] context.
 */
class Stills(private val context: Context) : Closeable {
    /**
     * Either an image with its [asset], or a [text] in a [size], with lines as wide as [lines]. OpenGL can
     * draw one that [isScaled] in any size up to that.
     */
    private class Still(val asset: Long, val text: Text?, val size: Long, val lines: Long, val isScaled: Boolean) {
        var texture = 0
        var bytes = 0

        /** Where the pixels of a text go, from the top left of its rectangle, in 1/256 canvas pixels. */
        var left = 0L
        var top = 0L
        var width = 0L
        var height = 0L

        var usedIn = 0L
    }

    private val stills = ArrayList<Still>()
    private val names = IntArray(1)
    private var bytes = 0L
    private var frame = 0L
    private val largestSide = minOf(
        IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0],
        ImageFile.LARGEST_SIDE,
    )

    /** What one frame needs is never removed while it is drawn. */
    fun beginFrame() {
        frame++
    }

    /** Draws an image as it fits in the rectangle. Throws [VideoException] if it can't be read. */
    fun drawImage(canvas: CanvasRenderer, asset: Asset, x: Long, y: Long, width: Long, height: Long) {
        canvas.drawStill(image(asset).texture, x, y, width, height)
    }

    /** Draws an image that is turned or moves. */
    fun drawSoftImage(canvas: CanvasRenderer, asset: Asset, at: CanvasRenderer.Spot) =
        canvas.drawStillSoft(image(asset).texture, at)

    private fun image(asset: Asset): Still = find(asset.id, null, 0, 0, isScaled = true)
        ?: add(Still(asset.id, null, 0, 0, isScaled = true)) { ImageFile.decode(context, asset.uri.toUri(), largestSide) }

    /**
     * Draws [text] with letters that are [size] high, in the middle of the height of a rectangle. Its
     * lines are as wide as the rectangle. All numbers are in 1/256 canvas pixels.
     */
    fun drawText(canvas: CanvasRenderer, text: Text, size: Long, x: Long, y: Long, width: Long, height: Long) {
        val still = text(text, size, width, isScaled = false)
        // On whole pixels, letters are as sharp as they can be.
        val left = Math.floorDiv(x + still.left + UNITS / 2, UNITS) * UNITS
        val top = Math.floorDiv(y + height / 2 + still.top + UNITS / 2, UNITS) * UNITS
        canvas.drawStill(still.texture, left, top, still.width, still.height)
    }

    /**
     * Draws [text] when it is turned or moves. It is written only once, as [largest] as its letters get on
     * the canvas [on], and OpenGL makes it smaller. Another bitmap for every frame would make it stutter.
     * [at] has the middle of its rectangle, and gets where the letters are.
     */
    fun drawSoftText(canvas: CanvasRenderer, text: Text, size: Long, largest: Long, on: Canvas, at: CanvasRenderer.Spot) {
        // A text that Rust has not placed yet, because fingers move it, can be larger than it will be.
        val written = maxOf(size, largest)
        // The lines are as wide as the canvas. This must not depend on the rounded size of one frame.
        val lines = (written * (on.width * 1_000_000.0 / (text.size.toDouble() * minOf(on.width, on.height)))).roundToLong()
        val still = text(text, written, lines, isScaled = true)
        val smaller = size.toDouble() / written
        at.box(
            (still.left - lines / 2.0) * smaller, still.top * smaller,
            still.width * smaller, still.height * smaller,
        )
        canvas.drawStillSoft(still.texture, at)
    }

    private fun text(text: Text, size: Long, lines: Long, isScaled: Boolean): Still = find(0, text, size, lines, isScaled)
        ?: Still(0, text, size, lines, isScaled).let { new -> add(new) { write(new, text) } }

    override fun close() {
        for (still in stills) delete(still)
        stills.clear()
        bytes = 0
    }

    /** Runs for every frame, so it makes no iterator. */
    private fun find(asset: Long, text: Text?, size: Long, lines: Long, isScaled: Boolean): Still? {
        for (at in stills.indices) {
            val still = stills[at]
            if (
                still.asset == asset && still.size == size && still.lines == lines && still.isScaled == isScaled &&
                still.text == text
            ) {
                still.usedIn = frame
                return still
            }
        }
        return null
    }

    private fun add(still: Still, make: () -> Bitmap): Still {
        val bitmap = make()
        try {
            // The smaller copies take another third.
            still.bytes = bitmap.allocationByteCount + if (still.isScaled) bitmap.allocationByteCount / 3 else 0
            while (bytes + still.bytes > MOST_BYTES) {
                val oldest = stills.filter { it.usedIn != frame }.minByOrNull { it.usedIn } ?: break
                stills.remove(oldest)
                bytes -= oldest.bytes
                delete(oldest)
            }
            still.texture = upload(bitmap, still.isScaled)
        } finally {
            bitmap.recycle()
        }
        still.usedIn = frame
        bytes += still.bytes
        stills += still
        return still
    }

    private fun upload(bitmap: Bitmap, isScaled: Boolean): Int {
        GLES30.glGenTextures(1, names, 0)
        val texture = names[0]
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        // A photo is often much larger than the canvas. Without smaller copies it would flicker.
        val smaller = if (isScaled) GLES30.GL_LINEAR_MIPMAP_LINEAR else GLES30.GL_LINEAR
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, smaller)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        if (isScaled) GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            GLES30.glDeleteTextures(1, names, 0)
            throw VideoException(VideoException.UNSUPPORTED, "OpenGL error 0x${Integer.toHexString(error)} for a picture")
        }
        return texture
    }

    private fun delete(still: Still) {
        names[0] = still.texture
        GLES30.glDeleteTextures(1, names, 0)
    }

    /**
     * Writes [text] on transparent ground, and notes in [still] where it goes.
     *
     * The lines are always worked out for letters of the same size, and only then made larger or
     * smaller. So no word moves to another line while someone changes the size of the picture.
     */
    private fun write(still: Still, text: Text): Bitmap {
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG or TextPaint.LINEAR_TEXT_FLAG)
        paint.typeface = typeface(text.font)
        paint.textSize = LETTERS
        paint.color = OPAQUE or text.color
        val lineWidth = maxOf((LETTERS.toDouble() * still.lines / still.size).roundToInt(), 1)
        val isRightToLeft = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text.text, 0, text.text.length)
        val layout = StaticLayout.Builder.obtain(text.text, 0, text.text.length, paint, lineWidth)
            .setAlignment(
                when {
                    text.align == Align.CENTER -> Layout.Alignment.ALIGN_CENTER
                    // Android means the start and the end of a line, which can be on either side.
                    (text.align == Align.LEFT) != isRightToLeft -> Layout.Alignment.ALIGN_NORMAL
                    else -> Layout.Alignment.ALIGN_OPPOSITE
                },
            )
            .build()
        // Some letters reach a little over their line.
        val left = (0 until layout.lineCount).minOf(layout::getLineLeft) - LETTERS / 2
        val right = (0 until layout.lineCount).maxOf(layout::getLineRight) + LETTERS / 2
        val top = -LETTERS / 2
        val bottom = layout.height + LETTERS / 2

        val exact = still.size / (LETTERS * UNITS.toFloat())
        val scale = minOf(exact, largestSide / (right - left), largestSide / (bottom - top))
        val bitmap = createBitmap(
            ceil((right - left) * scale).toInt().coerceIn(1, largestSide),
            ceil((bottom - top) * scale).toInt().coerceIn(1, largestSide),
        )
        Paper(bitmap).withScale(scale, scale) {
            translate(-left, -top)
            layout.draw(this)
        }
        // Usually one pixel of the bitmap is one pixel of the canvas.
        val larger = (exact / scale).toDouble()
        still.width = (bitmap.width * larger * UNITS).roundToLong()
        still.height = (bitmap.height * larger * UNITS).roundToLong()
        still.left = (left.toDouble() * exact * UNITS).roundToLong()
        still.top = ((top - layout.height / 2.0) * exact * UNITS).roundToLong()
        return bitmap
    }

    private companion object {
        /** Rust measures in 1/256 pixels. */
        const val UNITS = 256L

        /** The height of letters while the lines are worked out. */
        const val LETTERS = 100f
        const val OPAQUE = 0xFF shl 24

        /** Three photos as large as they can be. */
        const val MOST_BYTES = 256L * 1024 * 1024
    }
}

/** Every phone has all of these, but makers can use their own letters for them. */
internal fun typeface(font: Font): Typeface = when (font) {
    Font.SANS -> Typeface.SANS_SERIF
    Font.BOLD -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    Font.SERIF -> Typeface.SERIF
    Font.MONO -> Typeface.MONOSPACE
    Font.CONDENSED -> Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    Font.CURSIVE -> Typeface.create("cursive", Typeface.NORMAL)
}
