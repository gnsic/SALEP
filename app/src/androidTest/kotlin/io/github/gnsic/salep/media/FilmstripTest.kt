// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Thumbnail
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Makes real thumbnails, and reads the frame number in each of them. */
class FilmstripTest {
    private val root = File(Fixtures.context.cacheDir, "filmstrip-test")
    private val ready = LinkedBlockingQueue<Unit>()
    private lateinit var project: SavedProject
    private lateinit var filmstrip: Filmstrip

    /** Runs on the filmstrip's own thread, right after a thumbnail and before the next one. */
    @Volatile
    private var afterEach: () -> Unit = {}

    @Before
    fun start() {
        root.deleteRecursively()
        project = ProjectStore(root).create("Filmstrip", Timebase.FPS_30, Canvas(320, 180))
        filmstrip = Filmstrip(Fixtures.context) {
            afterEach()
            ready.add(Unit)
        }
    }

    @After
    fun stop() {
        filmstrip.close()
        project.close()
        root.deleteRecursively()
    }

    /** One thumbnail for every frame of a clip that is added at the end. */
    private fun import(clip: String): List<Thumbnail> {
        val info = VideoFile.open(Fixtures.context, Fixtures.uri(clip)).use { it.read() }
        project.import(info.toJson(), info.index, project.state.length)
        val added = project.state.clips.last()
        return project.filmstrip(added, added.start, added.end, 1)
    }

    private fun want(thumbnails: List<Thumbnail>) = filmstrip.want(project, project.state.assets, thumbnails, HEIGHT)

    private fun picture(thumbnail: Thumbnail): Bitmap? =
        filmstrip.picture(thumbnail.asset, thumbnail.sourceFrame, HEIGHT)?.asAndroidBitmap()

    private fun waitFor(count: Int) =
        repeat(count) { assertNotNull("thumbnail $it never came", ready.poll(30, TimeUnit.SECONDS)) }

    /** An export may need the only decoder. */
    @Test
    fun aPauseFreesTheDecoder() {
        filmstrip.pause()
        val thumbnails = import("cfr").take(3)
        want(thumbnails)
        assertEquals("nothing is made", null, ready.poll(1, TimeUnit.SECONDS))
        filmstrip.resume()
        waitFor(3)
        assertNotNull(picture(thumbnails[2]))
    }

    @Test
    fun everyThumbnailShowsItsOwnFrame() {
        for (clip in listOf("cfr", "bframes", "vfr")) {
            val thumbnails = import(clip)
            val frames = thumbnails.map { it.sourceFrame }.distinct()
            val started = System.nanoTime()
            want(thumbnails)
            waitFor(frames.size)
            Log.i("SalepTest", "$clip: ${frames.size} thumbnails in ${(System.nanoTime() - started) / 1_000_000} ms")
            assertEquals(clip, thumbnails.map { it.sourceFrame.toInt() }, thumbnails.map { Fixtures.numberIn(picture(it)!!) })
        }
    }

    @Test
    fun rotatedVideoIsUpright() {
        for (clip in listOf("cfr", "rot90", "rot180", "rot270")) {
            val thumbnail = import(clip)[5]
            want(listOf(thumbnail))
            waitFor(1)
            val picture = picture(thumbnail)!!
            val isPortrait = clip == "rot90" || clip == "rot270"
            assertEquals(clip, if (isPortrait) HEIGHT * 9 / 16 else HEIGHT * 16 / 9, picture.width)
            assertEquals(clip, 5, Fixtures.numberIn(picture))
            val corners = listOf(0 to 0, 7 to 0, 0 to 4, 7 to 4).map { (column, row) ->
                val color = picture.getPixel((column * 2 + 1) * picture.width / 16, (row * 2 + 1) * picture.height / 10)
                listOf(Color.red(color), Color.green(color), Color.blue(color)).map { it > 110 }
            }
            val (red, green, blue, yellow) = corners
            assertEquals(clip, listOf(true, false, false), red)
            assertEquals(clip, listOf(false, true, false), green)
            assertEquals(clip, listOf(false, false, true), blue)
            assertEquals(clip, listOf(true, true, false), yellow)
        }
    }

    @Test
    fun theMostUrgentComesFirstAndNothingIsMadeTwice() {
        val all = import("cfr")
        val order = listOf(50, 10, 70, 11).map { all[it] }
        val seen = mutableListOf<Long>()
        afterEach = { order.filter { picture(it) != null && it.sourceFrame !in seen }.mapTo(seen) { it.sourceFrame } }
        want(order)
        waitFor(4)
        assertEquals(listOf<Long>(50, 10, 70, 11), seen)

        want(order + all[12])
        waitFor(1)
        assertNotNull(picture(all[12]))
        assertEquals("made again", null, ready.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun whatHasLeftTheScreenIsNotDecoded() {
        val all = import("cfr")
        // As if someone had scrolled on right after the first thumbnail.
        afterEach = {
            afterEach = {}
            want(listOf(all[80]))
        }
        want(all.take(60))
        waitFor(2)
        assertEquals("still working on old ones", null, ready.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(listOf<Long>(0, 80), all.filter { picture(it) != null }.map { it.sourceFrame })
    }

    @Test
    fun aLostVideoDoesNotStopTheOthers() {
        val lost = import("rot180")
        val good = import("cfr")
        File(Fixtures.context.cacheDir, "rot180.mp4").delete()
        want(lost + good.take(3))
        waitFor(3)
        assertTrue(good.take(3).all { picture(it) != null })
        assertTrue(lost.all { picture(it) == null })
    }

    /** Decoding can stop in the middle of a group, and go on from there. */
    @Test
    fun aStoppedDecoderStillFindsTheRightFrame() {
        val times = import("bframes").map { it.timeUs }
        val events = HandlerThread("events").apply { start() }
        val egl = Egl()
        val canvas = CanvasRenderer()
        val decoder = VideoDecoder(
            Fixtures.context, Fixtures.uri("bframes"), project.index(project.state.assets.last().id)!!, Handler(events.looper),
        )
        try {
            for ((stopped, next) in listOf(25 to 25, 20 to 28, 27 to 3, 50 to 45)) {
                var left = 5
                assertFalse(decoder.decode(times[stopped]) { left-- > 0 })
                assertTrue(decoder.decode(times[next]))
                canvas.begin(Canvas(320, 180))
                // Upside down, like the thumbnails.
                canvas.draw(decoder.texture, decoder.matrix, 0, 180 * 256, 320 * 256, -180 * 256, 0)
                val pixels = ByteBuffer.allocateDirect(320 * 180 * 4)
                GLES30.glReadPixels(
                    0, 0, 320, 180, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels,
                )
                val picture = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
                assertEquals("after stopping on the way to $stopped", next, Fixtures.numberIn(picture))
            }
        } finally {
            decoder.close()
            canvas.close()
            egl.close()
            events.quit()
        }
    }

    private companion object {
        const val HEIGHT = 144
    }
}
