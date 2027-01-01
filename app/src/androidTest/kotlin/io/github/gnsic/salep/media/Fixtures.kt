// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** The clips made by `scripts/make-fixtures.sh`. */
object Fixtures {
    init { // TEMPORARY
        VideoDecoder.waitForNext =
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("old") == null
        android.util.Log.i("SalepTest", "waits for the next frame: ${VideoDecoder.waitForNext}")
    }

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
}
