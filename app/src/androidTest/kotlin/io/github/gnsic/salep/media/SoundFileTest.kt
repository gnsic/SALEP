// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.net.Uri
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What an import reads from a sound file. */
class SoundFileTest {
    private fun read(uri: Uri) = SoundFile.read(Fixtures.context, uri).toJson()

    @Test
    fun lengthAndStartAreFound() {
        // The sound that was put in is 2.5 seconds long. AAC and MP3 can only store whole packets.
        for ((name, startUs) in listOf("song.m4a" to -23_220L, "song.mp3" to 0L)) {
            val song = read(Fixtures.file(name))
            assertEquals("audio" to name, song.getString("kind") to song.getString("name"))
            assertTrue("$song", abs(song.getLong("audioOriginUs") - startUs) <= 1)
            assertTrue("$song", song.getLong("durationUs") in 2_490_000..2_580_000)
        }
        val second = read(Fixtures.wav("second.wav", ShortArray(96_000)))
        assertTrue("$second", second.getLong("durationUs") in 990_000..1_010_000)
        assertEquals(0, second.getLong("audioOriginUs"))
    }

    @Test
    fun filesWithoutSoundAreRefused() {
        val silent = assertThrows(VideoException::class.java) { read(Fixtures.uri("cfr")) }
        assertEquals(VideoException.NO_SOUND, silent.code)
        val text = File(Fixtures.context.cacheDir, "text.mp3").apply { writeText("This is not a song.") }
        val unreadable = assertThrows(VideoException::class.java) { read(Uri.fromFile(text)) }
        assertEquals(VideoException.UNREADABLE, unreadable.code)
    }
}
