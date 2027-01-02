// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The clips made by `scripts/make-fixtures.sh`. */
object Fixtures {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets get() = InstrumentationRegistry.getInstrumentation().context.assets

    /** Copies a clip to a file, because the app opens videos by their address. */
    fun uri(name: String): Uri = file("$name.mp4")

    /** Any file of the fixtures, by its whole name. */
    fun file(name: String): Uri {
        val file = File(context.cacheDir, name)
        assets.open("fixtures/$name").use { from -> file.outputStream().use(from::copyTo) }
        return Uri.fromFile(file)
    }

    /** A sound file that holds exactly [samples], left and right in turns, at 48 kHz. */
    fun wav(name: String, samples: ShortArray): Uri {
        val bytes = ByteBuffer.allocate(44 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + samples.size * 2).put("WAVEfmt ".toByteArray()).putInt(16)
        bytes.putShort(1).putShort(2).putInt(48_000).putInt(48_000 * 4).putShort(4).putShort(16)
        bytes.put("data".toByteArray()).putInt(samples.size * 2)
        samples.forEach(bytes::putShort)
        return Uri.fromFile(File(context.cacheDir, name).apply { writeBytes(bytes.array()) })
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
