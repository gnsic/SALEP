// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Shows frames in a window, and reads the pixels that arrive there. */
class PreviewTest {
    private val root = File(Fixtures.context.cacheDir, "preview-test")
    private val shown = LinkedBlockingQueue<Shown>()
    private lateinit var project: SavedProject
    private lateinit var preview: Preview

    @Before
    fun start() {
        root.deleteRecursively()
        project = ProjectStore(root).create("Preview", Timebase.FPS_30, Canvas(320, 180))
        preview = Preview(Fixtures.context, shown::add)
    }

    @After
    fun stop() {
        preview.close()
        project.close()
        root.deleteRecursively()
    }

    private fun window(width: Int, height: Int) = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

    private fun import() {
        val info = VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use { it.read() }
        project.import(info.toJson(), info.index, 0)
    }

    /** Waits until the window shows [number], or black if it is null. */
    private fun ImageReader.check(number: Int?) {
        var seen: Any? = "nothing"
        repeat(150) {
            acquireLatestImage()?.use { image ->
                val plane = image.planes[0]
                fun green(column: Int, row: Int): Int {
                    val x = (column * 2 + 1) * image.width / 16
                    val y = (row * 2 + 1) * image.height / 10
                    return plane.buffer.get(y * plane.rowStride + x * plane.pixelStride + 1).toInt() and 0xFF
                }
                val isBlack = (0..7).all { column -> (0..4).all { green(column, it) == 0 } }
                seen = if (isBlack) null else (0..7).sumOf { if (green(it, 1) > 120) 128 shr it else 0 }
            }
            if (seen == number) return
            Thread.sleep(100)
        }
        assertEquals(number, seen)
    }

    private fun next(): Shown? = shown.poll(15, TimeUnit.SECONDS)

    @Test
    fun framesReachTheWindow() {
        import()
        window(640, 360).use { window ->
            preview.attach(window.surface, 640, 360)
            for (frame in listOf(0L, 1L, 40L, 7L)) {
                preview.show(project, project.state, frame)
                assertEquals(Shown.PICTURE, next())
                window.check(frame.toInt())
            }
        }
    }

    @Test
    fun theCanvasCanChangeWhileItIsOnScreen() {
        window(640, 360).use { window ->
            preview.attach(window.surface, 640, 360)
            for (size in listOf(320, 640, 1280, 320, 1920)) {
                project.apply(Command.setCanvas(Canvas(size, size * 9 / 16 / 2 * 2)))
                preview.show(project, project.state, 0)
                assertEquals(Shown.GAP, next())
                window.check(null)
            }
            import()
            preview.show(project, project.state, 3)
            assertEquals(Shown.PICTURE, next())
            window.check(3)
        }
    }

    /** Decoding a frame twice would take twice as long. */
    @Test
    fun aFrameForANewWindowIsDrawnOnce() {
        val thread = Thread.getAllStackTraces().keys.filterIsInstance<HandlerThread>()
            .filter { it.name == "preview" }.maxBy { @Suppress("DEPRECATION") it.id }
        val handler = Handler(thread.looper)
        window(640, 360).use { window ->
            // The preview is busy while both are asked for.
            val isFree = CountDownLatch(1)
            handler.post { isFree.await(15, TimeUnit.SECONDS) }
            preview.attach(window.surface, 640, 360)
            preview.show(project, project.state, 0)
            isFree.countDown()
            val isDone = CountDownLatch(1)
            handler.post(isDone::countDown)
            assertTrue(isDone.await(15, TimeUnit.SECONDS))
            assertEquals(listOf(Shown.GAP), shown.toList())
            window.check(null)
        }
    }

    @Test
    fun theWindowCanChangeOrGoAway() {
        import()
        preview.show(project, project.state, 5)
        assertEquals(Shown.PICTURE, next())
        window(640, 360).use { window ->
            preview.attach(window.surface, 640, 360)
            window.check(5)
            // Android reports a new size with the same surface.
            preview.attach(window.surface, 640, 360)
            window.check(5)
            preview.detach()
        }
        preview.show(project, project.state, 6)
        window(320, 180).use { window ->
            preview.attach(window.surface, 320, 180)
            window.check(6)
        }
    }
}
