// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.PixelFormat
import android.media.AudioFormat
import android.media.ImageReader
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.math.abs
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Plays projects, and compares every picture that reaches a window with what is heard then. */
class PlaybackTest {
    private val root = File(Fixtures.context.cacheDir, "playback-test")
    private val playback = Playback(Fixtures.context)
    private val preview = Preview(Fixtures.context) {}
    private val windowThread = HandlerThread("window").apply { start() }
    private lateinit var project: SavedProject

    private class Seen(val number: Int?, val heard: Long)

    private val seen = Collections.synchronizedList(ArrayList<Seen>())

    @Before
    fun start() {
        root.deleteRecursively()
        project = ProjectStore(root).create("Playback", Timebase.FPS_30, Canvas(320, 180))
    }

    @After
    fun stop() {
        preview.close()
        playback.close()
        project.close()
        windowThread.quit()
        root.deleteRecursively()
    }

    private fun import(clip: String = "audio-late") {
        val info = VideoFile.open(Fixtures.context, Fixtures.uri(clip)).use { it.read() }
        project.import(info.toJson(), info.index, project.state.length)
    }

    private fun play(from: Long = 0): Playback.Run =
        playback.play(project, project.state, from).also { preview.follow(project, project.state, it) }

    /** Runs [body] with a window that notes the number in each picture, and the frame that is heard. */
    private fun withWindow(clock: () -> PlaybackClock?, body: () -> Unit) {
        ImageReader.newInstance(320, 180, PixelFormat.RGBA_8888, 3).use { window ->
            window.setOnImageAvailableListener({ reader ->
                reader.acquireLatestImage()?.use { image ->
                    val heard = clock()?.frame()
                    val plane = image.planes[0]
                    fun isWhite(column: Int, row: Int): Boolean {
                        val (x, y) = (column * 2 + 1) * image.width / 16 to (row * 2 + 1) * image.height / 10
                        return plane.buffer.get(y * plane.rowStride + x * plane.pixelStride + 1).toInt() and 0xFF > 120
                    }
                    val isNumber = (0..7).all { isWhite(it, 1) != isWhite(it, 3) }
                    val number = if (isNumber) (0..7).sumOf { if (isWhite(it, 1)) 128 shr it else 0 } else null
                    if (heard != null) seen += Seen(number, heard)
                }
            }, Handler(windowThread.looper))
            preview.attach(window.surface, 320, 180)
            body()
            preview.detach()
            // Nothing may draw on the window once it is closed.
            window.setOnImageAvailableListener(null, null)
        }
    }

    private fun Playback.Run.awaitEnd(each: () -> Unit = {}) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        var last = 0L
        while (!hasEnded) {
            val now = frame()
            assertTrue("the clock went back from $last to $now", now >= last)
            last = now
            each()
            assertTrue("playback never ended, but stays at $now", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(5)
        }
        assertFalse("no sound card", isRefused)
    }

    private fun awaitPicture(number: Int?) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (seen.lastOrNull()?.number != number) {
            assertTrue("$number never came, only ${seen.lastOrNull()?.number}", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(20)
        }
    }

    /** The number of the source frame at a frame of the timeline, or null in a gap. */
    private fun numberAt(frame: Long): Int? = project.state.clipAt(frame)?.let { (frame - it.start + it.sourceIn).toInt() }

    @Test
    fun theClockKeepsRealTime() {
        import()
        // Without the picture, so that even a slow computer has enough time for the sound.
        val run = playback.play(project, project.state, 0)
        while (run.frame() == 0L) SystemClock.sleep(1)
        val began = SystemClock.elapsedRealtimeNanos()
        val first = run.frame()
        run.awaitEnd()
        val took = (SystemClock.elapsedRealtimeNanos() - began) / 1_000_000
        val expected = (project.state.length - first) * 1_000 / 30
        Log.i("SalepTest", "playback took $took ms for $expected ms")
        assertEquals("the last frame stays", project.state.length - 1, run.frame())
        // The sound card of an emulator takes its sound in bigger pieces than a real one.
        assertTrue("$took ms instead of $expected ms", abs(took - expected) < 250)
    }

    @Test
    fun picturesMatchTheSoundAcrossCuts() {
        // The second half, then a gap, then the first half.
        import()
        val whole = project.state.clips.single()
        val half = whole.length / 2
        project.apply(Command.split(whole.id, half))
        val (first, second) = project.state.clips
        project.apply(Command.drop(first.id, Grip.CLIP, whole.length + 10))
        project.apply(Command.drop(second.id, Grip.CLIP, 0))
        assertEquals(listOf(second.id, first.id), project.state.clips.map { it.id })

        var run: Playback.Run? = null
        withWindow({ run }) {
            run = play()
            run!!.awaitEnd()
            awaitPicture(numberAt(project.state.length - 1))
        }
        val lags = seen.filter { it.heard > 0 }.map { (number, heard) ->
            (0L..60L).firstOrNull { heard - it >= 0 && numberAt(heard - it) == number }
                ?: throw AssertionError("$number was shown at frame $heard, where ${numberAt(heard)} belongs")
        }
        val numbers = seen.mapNotNull { it.number }.distinct()
        Log.i("SalepTest", "pictures: ${seen.size} of ${project.state.length}, most frames late: ${lags.max()}, on time: ${lags.count { it <= 1 }}")
        assertTrue("both clips were seen: $numbers", numbers.any { it < half } && numbers.any { it >= half })
        assertTrue("the gap was seen", seen.any { it.number == null && it.heard in half..half + 20 })
        assertTrue("pictures are late: $lags", lags.sorted()[lags.size / 2] <= 2)
    }

    private operator fun Seen.component1() = number
    private operator fun Seen.component2() = heard

    @Test
    fun editingWhilePlayingIsSafe() {
        import()
        import("audio-early")
        val random = Random(5)
        var run: Playback.Run? = null
        withWindow({ run }) {
            val playing = play().also { run = it }
            playing.awaitEnd {
                // What the editor does when someone splits, undoes and redoes as fast as possible.
                val at = random.nextLong(project.state.length)
                when {
                    random.nextInt(3) == 0 && project.state.canUndo -> project.undo()
                    random.nextInt(3) == 0 && project.state.canRedo -> project.redo()
                    else -> project.state.clipAt(at)?.takeIf { it.start < at }?.let { project.apply(Command.split(it.id, at)) }
                }
                if (project.state.clips.isEmpty()) project.redo()
                playing.state = project.state
                preview.follow(project, project.state, playing)
            }
            assertFalse(playing.isMissingSound)
            // Afterwards everything still works.
            preview.show(project, project.state, 12)
            awaitPicture(numberAt(12))
        }
    }

    @Test
    fun startingAndStoppingQuicklyIsSafe() {
        import()
        val random = Random(3)
        repeat(25) {
            val from = random.nextLong(project.state.length)
            val run = play(from)
            SystemClock.sleep(random.nextLong(60))
            assertTrue(run.frame() >= from)
            playback.stop()
            preview.show(project, project.state, run.frame())
        }
        val run = play(project.state.length - 20)
        run.awaitEnd()
        assertEquals(project.state.length - 1, run.frame())
    }

    /** Memory that has to be cleaned up later would make the picture stutter. */
    @Suppress("DEPRECATION")
    @Test
    fun playingMakesAlmostNoObjects() {
        fun perFrame(from: Long, to: Long): Double {
            val run = play(from)
            while (run.frame() < from + 10) SystemClock.sleep(5)
            val first = run.frame()
            Debug.startAllocCounting()
            while (run.frame() < to) SystemClock.sleep(5)
            val count = Debug.getGlobalAllocCount()
            Debug.stopAllocCounting()
            val frames = run.frame() - first
            playback.stop()
            return count.toDouble() / frames
        }
        import()
        val clip = project.state.clips.single()
        project.apply(Command.drop(clip.id, Grip.CLIP, 60))
        // Without a window, because a test that reads pictures makes many objects itself.
        val (gap, clips) = perFrame(0, 50) to perFrame(60, 110)
        Log.i("SalepTest", "objects per frame: ${"%.1f".format(gap)} in a gap, ${"%.1f".format(clips)} in a clip")
        // Android makes a few for every buffer of its decoders, and some in other threads.
        assertTrue("$gap in a gap", gap < 6)
        assertTrue("$clips in a clip", clips < 40)
    }

    /** What SALEP itself does for a frame, without Android's decoders. */
    @Suppress("DEPRECATION")
    @Test
    fun aFrameMakesNoObjects() {
        import()
        project.apply(Command.drop(project.state.clips.single().id, Grip.CLIP, 60))
        val state = project.state
        val (first, second) = FloatArray(4_096) to ShortArray(3_200)
        val (pcm, resampler) = Pcm(AudioFormat.ENCODING_PCM_16BIT, 2) to Resampler(44_100)
        val buffer = ByteBuffer.allocateDirect(8_192).order(ByteOrder.nativeOrder())
        Egl().use {
            FrameRenderer(Fixtures.context).use { pictures ->
                SoundRenderer(Fixtures.context).use { sound ->
                    fun frame(at: Long) {
                        assertEquals(Shown.GAP, pictures.draw(project, state, at))
                        sound.render(project, state, at)
                        project.frameAtSample(project.sampleAt(at))
                        pcm.toStereo(buffer, 0, 2_048, first, 0)
                        resampler.run(first, 0, 2_048, 100, 1_600, second, 0)
                    }
                    // The first time, classes are loaded.
                    frame(0)
                    Debug.startAllocCounting()
                    for (at in 1L..50L) frame(at)
                    val count = Debug.getThreadAllocCount()
                    Debug.stopAllocCounting()
                    assertEquals("objects in 50 frames", 0, count)
                }
            }
        }
    }
}
