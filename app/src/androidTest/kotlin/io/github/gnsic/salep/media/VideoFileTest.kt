// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.util.Log
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What an import reads from a file, compared with what FFmpeg says about the same file. */
class VideoFileTest {
    private fun read(clip: String) = VideoFile.open(Fixtures.context, Fixtures.uri(clip)).use { it.read() }

    @Test
    fun everyFrameTimeIsRead() {
        for (clip in listOf("cfr", "bframes", "opengop", "opengop-hevc", "vfr", "rot90", "audio-early")) {
            val times = read(clip).index.times.sorted()
            val expected = Fixtures.times(clip)
            assertEquals(clip, expected.size, times.size)
            // Both round to whole microseconds, but not in the same direction.
            val worst = times.zip(expected).maxOf { (time, wanted) -> abs(time - times.first() - wanted) }
            assertTrue("$clip is off by $worst µs", worst <= 1)
        }
    }

    @Test
    fun sizeAndRotationAreAsStored() {
        for ((clip, rotation) in listOf("cfr" to 0, "rot90" to 90, "rot180" to 180, "rot270" to 270)) {
            val json = read(clip).toJson()
            assertEquals(clip, "320 180 $rotation", listOf("width", "height", "rotation").joinToString(" ") { "${json.getInt(it)}" })
            assertEquals("$clip.mp4", json.getString("name"))
        }
    }

    /** 250 ms after or before the picture, less the 1024 samples that AAC adds in front. */
    @Test
    fun soundKeepsItsDistanceToThePicture() {
        for ((clip, expected) in listOf("audio-late" to 228_000L, "audio-early" to -273_220L)) {
            val info = read(clip)
            val offset = info.toJson().getLong("audioOriginUs") - info.index.times.min()
            Log.i("SalepTest", "$clip: the sound starts $offset µs after the picture")
            assertTrue("$clip: $offset µs", abs(offset - expected) <= 2)
        }
        assertTrue("no sound", read("cfr").toJson().isNull("audioOriginUs"))
    }

    @Test
    fun aMissingLengthIsWorkedOut() {
        val uri = Fixtures.uri("cfr")
        val file = File(uri.path!!)
        val bytes = file.readBytes()
        val header = String(bytes, Charsets.ISO_8859_1).indexOf("mdhd")
        // After the type come the version, two dates and the timescale.
        bytes.fill(0, header + 20, header + 24)
        file.writeBytes(bytes)
        val length = VideoFile.open(Fixtures.context, uri).use { it.read() }.toJson().getLong("durationUs")
        assertTrue("$length", length in 2_999_990..3_000_010)
    }

    @Test
    fun readingCanBeStopped() {
        val seen = mutableListOf<Float>()
        VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use { file ->
            file.read { seen += it }
            assertEquals("90 frames report once", 1, seen.size)
            assertTrue("$seen", seen.single() in 0.6f..0.8f)
            assertThrows(CancellationException::class.java) { file.read { throw CancellationException() } }
            assertEquals("and can start again", 90, file.read().index.times.size)
        }
    }
}
