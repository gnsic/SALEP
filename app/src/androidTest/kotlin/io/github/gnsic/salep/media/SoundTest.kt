// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.net.Uri
import android.util.Log
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Timebase
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Listens to the sound that playback and export use.
 *
 * In the test clips, the tone on the left rises from 200 Hz and the one on the right falls from
 * 4000 Hz, so every moment sounds different.
 *
 * AAC files leave out noise, and the decoder makes up its own. It is the same every time a file is
 * decoded from the start, but not after a jump. So only what is decoded in one go can be compared
 * bit by bit, and for the rest [check] allows a little noise.
 */
class SoundTest {
    private val root = File(Fixtures.context.cacheDir, "sound-test")
    private val store = ProjectStore(root)
    private val sound = SoundRenderer(Fixtures.context)
    private lateinit var project: SavedProject

    @Before
    fun start() {
        root.deleteRecursively()
        use(Timebase.FPS_29_97)
    }

    @After
    fun stop() {
        sound.close()
        project.close()
        root.deleteRecursively()
    }

    private fun use(timebase: Timebase) {
        project = store.create("Sound", timebase, Canvas(320, 180))
    }

    private fun import(clip: String) {
        val info = VideoFile.open(Fixtures.context, Fixtures.uri(clip)).use { it.read() }
        project.import(info.toJson(), info.index, project.state.length)
    }

    private fun render(renderer: SoundRenderer, frames: LongRange): ShortArray {
        val all = ShortArray(((project.sampleAt(frames.last + 1) - project.sampleAt(frames.first)) * 2).toInt())
        var at = 0
        for (frame in frames) {
            val count = renderer.render(project, project.state, frame) * 2
            renderer.samples.copyInto(all, at, 0, count)
            at += count
        }
        assertEquals("the frames leave no gap", all.size, at)
        return all
    }

    private val all get() = 0 until project.state.length

    /** The sound of the project, decoded from the start. */
    private fun whole() = SoundRenderer(Fixtures.context).use { render(it, all) }

    private fun check(what: String, expected: ShortArray, heard: ShortArray) {
        assertEquals(what, expected.size, heard.size)
        val wrong = expected.indices.sumOf { (heard[it] - expected[it]).toDouble().let { error -> error * error } }
        val share = wrong / expected.sumOf { it.toDouble() * it }
        // If it were one sample off, this would be over 0.05.
        assertTrue("$what: $share", share < 0.001)
    }

    private fun left(seconds: Double) = 0.4 * sin(2 * PI * (200 * seconds + 600 * seconds * seconds))

    private fun right(seconds: Double) = 0.4 * sin(2 * PI * (4_000 * seconds - 500 * seconds * seconds))

    /** How many samples too late the tones are, judged by everything from 0.3 to 1.9 s. */
    private fun delayOf(heard: ShortArray, startsAt: Double): Int = (-12..12).minBy { delay ->
        (14_400 until 91_200 step 7).sumOf { at ->
            val seconds = (at - delay) / 48_000.0 - startsAt
            val (left, right) = heard[at * 2] / 32_768.0 - left(seconds) to heard[at * 2 + 1] / 32_768.0 - right(seconds)
            left * left + right * right
        }
    }

    /** The start of the picture is at 0. Only Rust's numbers put the sound where it belongs. */
    @Test
    fun soundIsWhereItBelongsNextToThePicture() {
        // What the files say, which `VideoFileTest` checks too. The first one only counts milliseconds.
        for ((clip, rate, startUs) in listOf(Triple("audio-late", 48_000, 228_000), Triple("audio-early", 44_100, -273_220))) {
            project.close()
            use(Timebase.FPS_30)
            import(clip)
            // AAC adds 1024 samples in front of the tones.
            val delay = delayOf(whole(), startUs / 1_000_000.0 + 1_024.0 / rate)
            Log.i("SalepTest", "$clip: the sound is $delay samples of 48,000 per second too late")
            // The start is known to 1 µs for each track, and every step rounds down.
            assertTrue("$clip: $delay samples", abs(delay) <= 1)
        }
    }

    @Test
    fun beforeTheSoundStartsThereIsSilence() {
        import("audio-late")
        val heard = whole()
        // 228 ms.
        assertTrue(heard.take(10_944 * 2).all { it.toInt() == 0 })
        assertTrue(heard.drop(10_944 * 2).take(2_048 * 2).any { it.toInt() != 0 })
    }

    @Test
    fun splittingChangesNotOneSample() {
        for (clip in listOf("audio-late", "audio-early")) {
            project.close()
            use(Timebase.FPS_29_97)
            import(clip)
            val before = whole()
            for (at in listOf(7L, 20L, 21L, 41L)) {
                project.apply(Command.split(project.state.clipAt(at)!!.id, at))
            }
            assertEquals(5, project.state.clips.size)
            assertArrayEquals(clip, before, whole())
        }
    }

    /** These clips start with their media, so their sound must not move at all. */
    @Test
    fun anotherFrameRateChangesNotOneSample() {
        for (clip in listOf("audio-late", "audio-early")) {
            for (timebase in listOf(Timebase.FPS_23_976, Timebase.FPS_25, Timebase.FPS_60)) {
                project.close()
                use(Timebase.FPS_30)
                import(clip)
                project.apply(Command.split(project.state.clips.single().id, 21))
                val before = whole()
                project.apply(Command.setTimebase(timebase))
                val after = whole()
                // The end can move by half a frame.
                val both = minOf(before.size, after.size)
                assertTrue("$clip: ${before.size - both} and ${after.size - both}", both > before.size * 0.95)
                assertArrayEquals("$clip at ${timebase.label} fps", before.copyOf(both), after.copyOf(both))
            }
        }
    }

    /** Playback can start anywhere. */
    @Test
    fun startingInTheMiddleSoundsTheSame() {
        for (clip in listOf("audio-late", "audio-early")) {
            project.close()
            use(Timebase.FPS_29_97)
            import(clip)
            val whole = whole()
            val random = Random(1)
            repeat(20) {
                val first = random.nextLong(project.state.length - 3)
                val from = (project.sampleAt(first) * 2).toInt()
                val part = render(sound, first..first + 2)
                // The first moments of one clip are silent.
                if (first > 10) check("$clip from frame $first", whole.copyOfRange(from, from + part.size), part)
            }
            // The next clip has the same numbers, but is in another project.
            sound.close()
        }
    }

    @Test
    fun aMovedClipTakesItsSoundAlong() {
        import("audio-early")
        val before = whole()
        val last = project.apply(Command.split(project.state.clips[0].id, 30)).let { project.state.clips[1] }
        project.apply(Command.drop(last.id, Grip.CLIP, 50))
        val after = whole()
        val (cut, landed, end) = Triple(30L, 50L, project.state.length).let { (a, b, c) ->
            Triple(project.sampleAt(a).toInt() * 2, project.sampleAt(b).toInt() * 2, project.sampleAt(c).toInt() * 2)
        }
        assertArrayEquals("the first half stays", before.copyOf(cut), after.copyOf(cut))
        assertTrue("the gap is silent", after.copyOfRange(cut, landed).all { it.toInt() == 0 })
        // Frame 30 and frame 50 both start at a whole sample, 48048 and 80080.
        check("the second half", before.copyOfRange(cut, cut + end - landed), after.copyOfRange(landed, end))
    }

    /** Adds a sound file on a layer, and returns the ID of the layer. */
    private fun importSound(uri: Uri, frame: Long): Long {
        val before = project.state.tracks.map { it.id }
        project.importToLayer(SoundFile.read(Fixtures.context, uri).toJson(), null, frame)
        return project.state.tracks.map { it.id }.first { it !in before }
    }

    private fun noise(seed: Int, samples: Int, loudest: Int) =
        Random(seed).let { random -> ShortArray(samples * 2) { random.nextInt(-loudest, loudest).toShort() } }

    @Test
    fun aSoundFileIsHeardExactlyAsItIs() {
        val noise = noise(1, 24_000, 32_767)
        importSound(Fixtures.wav("noise.wav", noise), 10)
        val heard = whole()
        val start = project.sampleAt(10).toInt() * 2
        assertTrue("silent before", heard.copyOf(start).all { it.toInt() == 0 })
        assertArrayEquals(noise, heard.copyOfRange(start, start + noise.size).also { check(heard.size >= start + noise.size) })
    }

    @Test
    fun layersAreMixed() {
        val (first, second) = noise(1, 48_000, 30_000) to noise(2, 24_000, 30_000)
        val low = importSound(Fixtures.wav("first.wav", first), 0)
        importSound(Fixtures.wav("second.wav", second), 10)
        project.apply(Command.setVolume(low, 50))
        val start = project.sampleAt(10).toInt() * 2
        val expected = ShortArray(first.size) { at ->
            val other = second.getOrElse(at - start) { 0 }
            Math.floorDiv(first[at] * 50 + other * 100 + 50, 100).coerceIn(-32_768, 32_767).toShort()
        }
        assertArrayEquals(expected, whole().copyOf(expected.size))
    }

    /** Each layer has its own decoder, so they do not jump back and forth in the file. */
    @Test
    fun theSameFileCanBeOnTwoLayers() {
        val uri = Fixtures.file("song.m4a")
        val first = importSound(uri, 0)
        val second = importSound(uri, 10)
        fun alone(silent: Long): ShortArray {
            project.apply(Command.setVolume(silent, 0))
            return whole().also { project.undo() }
        }
        val (a, b) = alone(second) to alone(first)
        assertTrue(a.any { it.toInt() != 0 } && b.any { it.toInt() != 0 })
        val sum = ShortArray(a.size) { (a[it] + b[it]).coerceIn(-32_768, 32_767).toShort() }
        assertArrayEquals(sum, whole())
    }

    @Test
    fun asManyLayersAsPossibleAreHeard() {
        val uri = Fixtures.file("song.m4a")
        repeat(15) { importSound(uri, 0) }
        assertEquals(16, project.state.tracks.size)
        render(sound, 0..10L)
        assertFalse("every layer has a decoder", sound.isMissingSound)
    }

    /** The song starts with its first tone, without what AAC adds in front. */
    @Test
    fun aSongStartsAtOnce() {
        importSound(Fixtures.file("song.m4a"), 0)
        val delay = delayOf(whole(), 0.0)
        assertTrue("$delay samples", abs(delay) <= 1)
    }

    /** Android guesses where a moment is in an MP3 file, and here it guesses wrong. */
    @Test
    fun startingInTheMiddleOfAnMp3SoundsTheSame() {
        importSound(Fixtures.file("song.mp3"), 0)
        val whole = whole()
        for (first in listOf(50L, 20L, 33L, 7L, 41L)) {
            val from = (project.sampleAt(first) * 2).toInt()
            // Half a second has both a loud and a quiet part.
            val part = render(sound, first..first + 14)
            check("from frame $first", whole.copyOfRange(from, from + part.size), part)
        }
    }

    @Test
    fun clipsWithoutSoundAreSilent() {
        import("cfr")
        assertTrue(render(sound, all).all { it.toInt() == 0 })
        assertFalse("that is not a problem", sound.isMissingSound)
    }

    @Test
    fun aVideoThatIsGoneIsSilent() {
        import("audio-late")
        File(Fixtures.uri("audio-late").path!!).delete()
        assertTrue(render(sound, all).all { it.toInt() == 0 })
        assertFalse("the preview says what is wrong", sound.isMissingSound)
        Fixtures.uri("audio-late")
        sound.retry()
        assertTrue("it is heard again", render(sound, all).any { it.toInt() != 0 })
    }

    /** It has no picture that could say so. */
    @Test
    fun aSoundFileThatIsGoneIsReported() {
        val uri = Fixtures.file("song.m4a")
        importSound(uri, 0)
        File(uri.path!!).delete()
        assertTrue(render(sound, all).all { it.toInt() == 0 })
        assertTrue(sound.isMissingSound)
    }
}
