// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** The clips made by `scripts/make-fixtures.sh`. */
object Fixtures {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets get() = InstrumentationRegistry.getInstrumentation().context.assets

    /** Copies a clip to a file, because the app opens videos by their address. */
    fun uri(name: String): Uri {
        val file = File(context.cacheDir, "$name.mp4")
        assets.open("fixtures/$name.mp4").use { from -> file.outputStream().use(from::copyTo) }
        return Uri.fromFile(file)
    }

    /** The time of every frame according to FFmpeg, in display order, with the first at 0. */
    fun times(name: String): List<Long> {
        val lines = assets.open("fixtures/$name.txt").bufferedReader().useLines { it.map(String::toLong).toList() }
        return lines.map { it - lines.first() }
    }

    /** The number in a picture that is [width] by [height] pixels, or null if its check is wrong. */
    fun numberIn(picture: Bitmap, left: Int = 0, top: Int = 0, width: Int = picture.width, height: Int = picture.height): Int? {
        fun isWhite(column: Int, row: Int): Boolean =
            Color.green(picture.getPixel(left + (column * 2 + 1) * width / 16, top + (row * 2 + 1) * height / 10)) > 120
        if ((0..7).any { isWhite(it, 1) == isWhite(it, 3) }) return null
        return (0..7).sumOf { if (isWhite(it, 1)) 128 shr it else 0 }
    }
}
