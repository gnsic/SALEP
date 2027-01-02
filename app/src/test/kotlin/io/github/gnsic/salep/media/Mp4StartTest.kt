// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Reads the same clips as the tests on Android. */
class Mp4StartTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun clip(name: String) = File("src/androidTest/assets/fixtures/$name.mp4")

    private fun read(file: File) = FileChannel.open(file.toPath(), StandardOpenOption.READ).use(Mp4Start::read)

    @Test
    fun findsWhenPictureAndSoundStart() {
        // The times of the first packets according to ffprobe. AAC starts 1024 samples before the
        // sound that was put in, and FFmpeg rounds the edit list to whole milliseconds.
        assertEquals(Mp4Start(0, 228_000), read(clip("audio-late")))
        assertEquals(Mp4Start(250_000, -23_220), read(clip("audio-early")))
    }

    @Test
    fun bFramesDoNotMoveTheStart() {
        assertEquals(Mp4Start(0, null), read(clip("cfr")))
        assertEquals(Mp4Start(0, null), read(clip("bframes")))
        assertEquals(Mp4Start(0, null), read(clip("vfr")))
    }

    /** Music has no picture. Its first 1024 samples are not meant to be heard. */
    @Test
    fun soundAloneIsEnough() {
        assertEquals(Mp4Start(null, -23_220), read(File("src/androidTest/assets/fixtures/song.m4a")))
    }

    @Test
    fun otherAndDamagedFilesAreNotGuessedAt() {
        val file = folder.newFile()
        assertNull(read(file))
        file.writeText("This is not a video, but it is longer than one box header.")
        assertNull(read(file))

        // Whatever is in the file, the reader ends and does not throw.
        val good = clip("audio-late").readBytes()
        val random = Random(1)
        repeat(3_000) {
            val bad = good.clone()
            // The tables are at the end.
            repeat(4) { bad[bad.size - 1 - random.nextInt(4_000)] = random.nextInt().toByte() }
            file.writeBytes(if (it % 3 == 0) bad.copyOf(random.nextInt(bad.size)) else bad)
            read(file)
        }
    }

    @Test
    fun noticesWhenAPartOfTheFileIsMissing() {
        fun isComplete(bytes: ByteArray): Boolean {
            val file = folder.newFile().apply { writeBytes(bytes) }
            return FileChannel.open(file.toPath(), StandardOpenOption.READ).use(Mp4Start::isComplete)
        }
        val good = clip("audio-late").readBytes()
        assertTrue(isComplete(good))
        assertFalse(isComplete(ByteArray(0)))
        val tables = (0 until good.size).first { at -> String(good, at, 4, Charsets.US_ASCII) == "moov" } - 4
        for (size in listOf(4, 20, tables / 2, tables, good.size / 2, good.size - 1)) assertFalse("$size", isComplete(good.copyOf(size)))
        // Android writes the tables in front of the picture, so they can be there without it.
        val turned = good.copyOfRange(tables, good.size) + good.copyOf(tables)
        assertTrue(isComplete(turned))
        assertFalse(isComplete(turned.copyOf(turned.size - 1)))
    }
}
