// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Curve
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.Property
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
            // The last picture has to be read before the window closes.
            window.setOnImageAvailableListener(null, null)
            val done = CountDownLatch(1)
            Handler(windowThread.looper).post(done::countDown)
            assertTrue(done.await(20, TimeUnit.SECONDS))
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
        // Silence, so that even a slow computer never runs out of sound.
        import()
        project.apply(Command.drop(project.state.clips.single().id, Grip.CLIP, 300))
        val run = playback.play(project, project.state, 0)
        fun timeAt(frame: Long): Long {
            while (run.frame() < frame) SystemClock.sleep(1)
            return SystemClock.elapsedRealtimeNanos() / 1_000_000
        }
        val took = -timeAt(30) + timeAt(120)
        Log.i("SalepTest", "90 frames at 30 fps took $took ms")
        assertTrue("$took ms instead of 3000 ms", abs(took - 3_000) < 150)
    }

    @Test
    fun playbackFollowsAnotherFrameRate() {
        // Silence, so that even a slow computer never runs out of sound.
        import()
        project.apply(Command.drop(project.state.clips.single().id, Grip.CLIP, 300))
        project.apply(Command.setTimebase(Timebase.FPS_60))
        val run = playback.play(project, project.state, 0)
        fun timeAt(frame: Long): Long {
            while (run.frame() < frame) SystemClock.sleep(1)
            return SystemClock.elapsedRealtimeNanos() / 1_000_000
        }
        val took = -timeAt(60) + timeAt(240)
        assertTrue("$took ms instead of 3000 ms", abs(took - 3_000) < 150)
        playback.stop()

        // Every picture of the video is there for two frames now.
        assertEquals(600, project.state.clips.single().start)
        withWindow({ run }) {
            preview.show(project, project.state, 625)
            awaitPicture(12)
        }
    }

    /** At first a sound card reports places where it only stands still. The clock must not run ahead. */
    @Test
    fun theClockIsRightFromTheStart() {
        // Silence, so that even a slow computer never runs out of sound.
        import()
        project.apply(Command.drop(project.state.clips.single().id, Grip.CLIP, 300))
        val ahead = List(8) {
            val run = playback.play(project, project.state, 0)
            val places = ArrayList<Pair<Long, Long>>()
            while (run.frame() < 45) {
                places += SystemClock.elapsedRealtimeNanos() / 1_000_000 to -run.millisUntil(60)
                SystemClock.sleep(3)
            }
            playback.stop()
            // Once it has settled, this is when the sound really started.
            val start = places.takeLast(20).map { (now, place) -> now - place }.sorted()[10]
            places.filter { (_, place) -> place > -2_000 }.maxOf { (now, place) -> place - (now - start) }
        }
        Log.i("SalepTest", "at the start, the clock is at most $ahead ms ahead")
        // An emulator sometimes stops for a moment, so one start alone says little.
        assertTrue("$ahead", ahead.sorted()[4] < 100)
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

    /**
     * Memory that has to be cleaned up later would make the picture stutter.
     *
     * Starting and opening videos makes many objects, but only once. So this compares a long run with
     * a short one, and counts only what the two threads of playback make.
     *
     * The picture waits for its time with one task per frame. Android 17 makes a new object for every
     * task of every app, where older versions use one again. So that is measured and left out.
     */
    @Suppress("DEPRECATION")
    @Test
    fun playingMakesAlmostNoObjects() {
        val threads = listOf("sound", "preview").map { name ->
            Thread.getAllStackTraces().keys.filterIsInstance<HandlerThread>().single { it.name == name && it.isAlive }
        }

        fun count(from: Long, frames: Long): List<Int> {
            val handlers = threads.map { Handler(it.looper) }
            handlers.forEach { it.post { Debug.resetThreadAllocCount() } }
            val run = play(from)
            while (run.frame() < from + frames) SystemClock.sleep(5)
            playback.stop()
            preview.show(project, project.state, from)
            val counts = IntArray(threads.size)
            val done = CountDownLatch(threads.size)
            handlers.forEachIndexed { at, handler ->
                handler.post {
                    counts[at] = Debug.getThreadAllocCount()
                    done.countDown()
                }
            }
            assertTrue(done.await(20, TimeUnit.SECONDS))
            return counts.toList()
        }

        /** What Android itself makes for a task that starts itself again. */
        fun perTask(): Double {
            val handler = Handler(threads[1].looper)
            val done = CountDownLatch(1)
            var left = 40
            var count = 0
            handler.post(object : Runnable {
                override fun run() {
                    if (left == 40) Debug.resetThreadAllocCount()
                    if (left-- > 0) {
                        handler.postDelayed(this, 1)
                    } else {
                        count = Debug.getThreadAllocCount()
                        done.countDown()
                    }
                }
            })
            assertTrue(done.await(20, TimeUnit.SECONDS))
            return count / 40.0
        }

        import()
        val asset = project.state.assets.single().id
        project.apply(Command.drop(project.state.clips.single().id, Grip.CLIP, 150))
        project.insert(asset, project.state.length)
        Debug.startAllocCounting()
        try {
            val task = perTask()
            Log.i("SalepTest", "objects that Android makes for a task: $task")
            for ((what, from, most) in listOf(Triple("a gap", 0L, 1), Triple("a clip", 150L, 20))) {
                count(from, 5)
                val (short, long) = count(from, 5) to count(from, 45)
                val perFrame = threads.indices.map { (long[it] - short[it]) / 40.0 }
                Log.i("SalepTest", "objects per frame in $what: ${perFrame[0]} for the sound, ${perFrame[1]} for the picture")
                // In a clip, Android makes a few for every buffer of its decoders.
                assertTrue("$perFrame in $what", perFrame[0] <= most && perFrame[1] - task <= most)
            }
        } finally {
            Debug.stopAllocCounting()
        }
    }

    /** Images and texts are made once, and then only drawn. */
    @Suppress("DEPRECATION")
    @Test
    fun imagesAndTextsMakeNoObjects() {
        val file = File(Fixtures.context.cacheDir, "logo.png")
        val logo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        file.outputStream().use { logo.compress(Bitmap.CompressFormat.PNG, 100, it) }
        project.importToLayer(ImageFile.read(Fixtures.context, Uri.fromFile(file)).toJson(), null, 0)
        project.apply(Command.addText(Text("Words", Font.SANS, 100_000, 0xFFFFFF, Align.CENTER), 0))
        Egl().use {
            FrameRenderer(Fixtures.context).use { pictures ->
                fun count(what: String) {
                    val state = project.state
                    for (at in 0L..1L) assertEquals(Shown.PICTURE, pictures.draw(project, state, at))
                    Debug.startAllocCounting()
                    for (at in 2L..51L) pictures.draw(project, state, at)
                    val count = Debug.getThreadAllocCount()
                    Debug.stopAllocCounting()
                    assertEquals("objects in 50 frames, $what", 0, count)
                }
                count("still")
                for (clip in project.state.tracks.flatMap { it.clips }) {
                    for (property in Property.entries) project.apply(Command.addKey(clip.id, 0, property))
                    val move = project.movePicture(clip, 60, Gesture(20_000, 9_000, 2_000_000, 90_000), threshold = 0)
                    project.apply(Command.drop(move))
                    val smooth = Curve.Bezier(420, 0, 580, 1_000)
                    for (property in Property.entries) project.apply(Command.setCurve(clip.id, 0, property, smooth))
                }
                count("moving, turning and getting larger")
            }
        }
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
