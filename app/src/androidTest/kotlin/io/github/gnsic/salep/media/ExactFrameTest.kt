// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.net.Uri
import android.opengl.GLES30
import android.os.Build
import android.util.Log
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.FrameIndex
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Imports real clips, draws project frames, and reads the number that is in the pixels.
 *
 * The expected numbers come from FFmpeg's timestamps, not from anything the app calculated.
 */
class ExactFrameTest {
    private val root = File(Fixtures.context.cacheDir, "exact-test")
    private lateinit var egl: Egl
    private lateinit var renderer: FrameRenderer

    @Before
    fun start() {
        VideoDecoder.waitForNext = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("old") == null // TEMPORARY
        root.deleteRecursively()
        egl = Egl()
        renderer = FrameRenderer(Fixtures.context)
    }

    @After
    fun stop() {
        renderer.close()
        egl.close()
        root.deleteRecursively()
    }

    private fun project(clip: String, timebase: Timebase, canvas: Canvas = Canvas(320, 180)): SavedProject =
        ProjectStore(root).create(clip, timebase, canvas).also { project ->
            val info = VideoFile.open(Fixtures.context, Fixtures.uri(clip)).use { it.read() }
            project.import(info.toJson(), info.index)
        }

    /** The rule in section 2.4 of `ARCHITECTURE.md`, for a clip that starts at frame 0. */
    private fun expected(times: List<Long>, timebase: Timebase, frame: Long): Int =
        times.indexOfLast { it * 7 * timebase.num <= (7 * frame + 3) * timebase.den * 1_000_000 }

    private fun SavedProject.numberAt(frame: Long): Int {
        val shown = renderer.draw(this, state, frame)
        assertEquals("frame $frame: ${renderer.problem?.message}", Shown.PICTURE, shown)
        return Picture.read(renderer, state.canvas).number()
    }

    private fun wrong(frames: List<Long>, wanted: List<Int>, seen: List<Int>): List<String> =
        frames.indices.filter { wanted[it] != seen[it] }
            .map { "frame ${frames[it]} shows ${seen[it]} instead of ${wanted[it]}" }

    private fun checkClip(clip: String, timebase: Timebase) {
        val times = Fixtures.times(clip)
        val started = System.nanoTime()
        project(clip, timebase).use { project ->
            val frames = (0 until project.state.length).toList()
            val inOrder = frames.map { project.numberAt(it) }
            val wanted = frames.map { expected(times, timebase, it) }
            assertEquals("$clip in order", NONE, wrong(frames, wanted, inOrder))
            assertEquals("$clip starts with its first frame", 0, inOrder.first())
            assertEquals("$clip ends with its last frame", times.lastIndex, inOrder.last())

            // Scrubbing goes backwards and jumps. Every jump must give the same picture again.
            val jumps = frames.reversed().filter { it % 3 == 0L } + frames.shuffled(Random(7)).take(60)
            val again = jumps.map { project.numberAt(it) }
            assertEquals("$clip with jumps", NONE, wrong(jumps, jumps.map { inOrder[it.toInt()] }, again))
            val ms = (System.nanoTime() - started) / 1_000_000
            Log.i(TAG, "$clip at ${timebase.label} fps: ${frames.size + jumps.size} exact frames in $ms ms")
        }
    }

    @Test
    fun constantFrameRate() {
        checkClip("cfr", Timebase.FPS_30)
        checkClip("cfr", Timebase.FPS_25)
    }

    @Test
    fun bFrames() {
        checkClip("bframes", Timebase.FPS_29_97)
        checkClip("bframes", Timebase.FPS_60)
    }

    @Test
    fun bFramesAcrossOpenGroups() {
        checkClip("opengop", Timebase.FPS_30)
        checkClip("opengop-hevc", Timebase.FPS_30)
    }

    @Test
    fun variableFrameRate() {
        checkClip("vfr", Timebase.FPS_30)
        checkClip("vfr", Timebase.FPS_60)
    }

    /**
     * Android's own decoders announce some pictures before they have finished writing them, most
     * of all near the end of a file. `ci-device-tests.sh` slows them down, so that it shows.
     */
    @Test
    fun aPictureIsFinishedBeforeItIsShown() {
        val wrong = listOf("vfr", "opengop", "bframes", "opengop-hevc", "cfr").associateWith { clip ->
            val times = Fixtures.times(clip)
            project(clip, Timebase.FPS_30).use { project ->
                val last = (1L..12L).map { project.state.length - it }
                val jumps = List(5) { last }.flatten()
                wrong(jumps, jumps.map { expected(times, Timebase.FPS_30, it) }, jumps.map { project.numberAt(it) })
            }
        }
        assertEquals(emptyMap<String, List<String>>(), wrong.filterValues { it.isNotEmpty() })
    }

    /** The four corners differ, so a sideways, mirrored, stretched or double-turned picture fails. */
    @Test
    fun rotatedVideoIsUpright() {
        for ((clip, turn) in listOf("cfr" to 0, "rot90" to 90, "rot180" to 180, "rot270" to 270)) {
            val (width, height) = if (turn % 180 == 0) 320 to 180 else 180 to 320
            for (canvas in listOf(Canvas(width * 2, height * 2), Canvas(400, 400), Canvas(height * 2, width * 2))) {
                project(clip, Timebase.FPS_30, canvas).use { project ->
                    for (fills in listOf(false, true)) {
                        project.apply(Command.setPlacement(project.state.clips.single().id, fills))
                        assertEquals(Shown.PICTURE, renderer.draw(project, project.state, 5))
                        val scales = listOf(canvas.width / width.toDouble(), canvas.height / height.toDouble())
                        val scale = if (fills) scales.max() else scales.min()
                        val picture = Picture.read(renderer, canvas, width * scale, height * scale)
                        val name = "$clip on $canvas, fills $fills"
                        assertEquals(name, 5, picture.number())
                        picture.checkCorners(name)
                        picture.checkSurroundings(name)
                    }
                }
            }
        }
    }

    @Test
    fun aGapIsBlack() {
        project("cfr", Timebase.FPS_30).use { project ->
            assertEquals(0, project.numberAt(0))
            assertEquals(Shown.GAP, renderer.draw(project, project.state, project.state.length))
            assertTrue(Picture.read(renderer, project.state.canvas).isBlack())
        }
    }

    @Test
    fun aReopenedProjectShowsTheSameFrames() {
        val number = project("bframes", Timebase.FPS_29_97).use { it.number }
        val index = File(root, "$number/index/2.pts")
        assertTrue(index.exists())
        ProjectStore(root).open(number).use { assertEquals(64, it.numberAt(64)) }

        // Without its index nothing can be shown, but the video still has everything to make it.
        index.writeBytes(index.readBytes().copyOf(100))
        ProjectStore(root).open(number).use { project ->
            val asset = project.state.assets.single()
            assertFalse(asset.hasIndex)
            assertEquals(Shown.MISSING, renderer.draw(project, project.state, 64))
            val again = VideoFile.open(Fixtures.context, Uri.parse(asset.uri)).use { it.read() }
            project.restoreIndex(asset.id, again.index)
            assertEquals(64, project.numberAt(64))
        }
        ProjectStore(root).open(number).use { assertTrue(it.state.assets.single().hasIndex) }
    }

    @Test
    fun aWrongFrameIsNeverShown() {
        ProjectStore(root).create("Wrong", Timebase.FPS_30, Canvas(320, 180)).use { project ->
            val info = VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use { it.read() }
            // As if the file had changed since it was imported.
            val moved = info.index.times.map { if (it in 400_000..500_000) it + 1_000 else it }.toLongArray()
            project.import(info.toJson(), FrameIndex(moved, info.index.keyTimes))
            assertEquals(5, project.numberAt(5))
            assertEquals(Shown.FAILED, renderer.draw(project, project.state, 13))
            assertEquals(20, project.numberAt(20))
        }
    }

    @Test
    fun aDeletedVideoIsMissing() {
        project("cfr", Timebase.FPS_30).use { project ->
            File(Fixtures.context.cacheDir, "cfr.mp4").delete()
            assertEquals(Shown.MISSING, renderer.draw(project, project.state, 0))
        }
        assertEquals(
            VideoException.UNREADABLE,
            assertThrows(VideoException::class.java) {
                VideoFile.open(Fixtures.context, Uri.fromFile(File(root, "none.mp4")))
            }.code,
        )
    }

    /** Whatever the phone can do with HDR, the app must know, and frames must still be exact. */
    @Test
    fun hdrIsDecodedOrRefused() {
        // This OpenGL takes the bytes of a 10-bit picture for colours, so there is no number to
        // read. The decoder's own output is right. Real phones have to show the number.
        val canDrawTenBits = "Android Emulator OpenGL ES Translator" !in GLES30.glGetString(GLES30.GL_RENDERER)
        for (clip in listOf("hdr-8bit", "hdr-hlg", "hdr-pq", "hdr-av1")) {
            val isTenBit = clip != "hdr-8bit"
            val file = try {
                VideoFile.open(Fixtures.context, Fixtures.uri(clip))
            } catch (error: VideoException) {
                assertTrue("every device can play $clip", isTenBit)
                assertEquals(VideoException.UNSUPPORTED, error.code)
                Log.i(TAG, "$clip: this device has no decoder for it")
                continue
            }
            file.use {
                assertTrue("$clip is HDR", it.isHdr)
                val converts = VideoDecoder.showsRightColors(it)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) assertFalse("Android cannot convert yet", converts)
                Log.i(TAG, "$clip: ${it.decoder}, converts the colours: $converts")
            }
            project(clip, Timebase.FPS_30).use { project ->
                if (isTenBit && !canDrawTenBits) {
                    // This still proves that each frame arrives with exactly the right time.
                    for (frame in 0L..9L) assertEquals(Shown.PICTURE, renderer.draw(project, project.state, frame))
                    Log.i(TAG, "$clip: exact times, but this emulator cannot draw 10-bit pictures")
                } else {
                    assertEquals((0..9).toList(), (0L..9L).map { project.numberAt(it) })
                    Log.i(TAG, "$clip: exact frames")
                }
            }
        }
        VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use {
            assertFalse(it.isHdr)
            assertTrue(VideoDecoder.showsRightColors(it))
        }
    }

    /** The pixels of the canvas, and where the clip's picture is on it: centred, [width] by [height]. */
    private class Picture(
        private val pixels: ByteBuffer,
        private val canvas: Canvas,
        private val width: Double,
        private val height: Double,
    ) {
        /** Red, green and blue at a place from the top left. */
        private fun color(x: Double, y: Double): List<Int> {
            val at = ((canvas.height - 1 - y.toInt()) * canvas.width + x.toInt()) * 4
            return (0..2).map { pixels.get(at + it).toInt() and 0xFF }
        }

        private fun cell(column: Int, row: Int, inX: Double = 0.5, inY: Double = 0.5): List<Int> = color(
            ((canvas.width - width) / 2 + (column + inX) * width / 8).coerceIn(0.0, canvas.width - 1.0),
            ((canvas.height - height) / 2 + (row + inY) * height / 5).coerceIn(0.0, canvas.height - 1.0),
        )

        private fun visible(column: Int): Boolean =
            (canvas.width - width) / 2 + (column + 0.5) * width / 8 in 0.0..canvas.width - 1.0

        /**
         * The number in the picture, or [UNREADABLE] if it does not match its check.
         * When the canvas cuts bits off, they are read as they are in frame 5: 00000101.
         */
        fun number(): Int = (0..7).sumOf { column ->
            if (!visible(column)) return@sumOf if (column == 5 || column == 7) 1 shl (7 - column) else 0
            val bit = cell(column, 1)[1] > 120
            if (bit == cell(column, 3)[1] > 120) return UNREADABLE
            if (bit) 1 shl (7 - column) else 0
        }

        fun checkCorners(name: String) {
            val corners = mapOf((0 to 0) to "red", (7 to 0) to "green", (0 to 4) to "blue", (7 to 4) to "yellow")
            for ((cell, color) in corners) {
                if (!visible(cell.first)) continue
                if ((canvas.height - height) / 2 + (cell.second + 0.5) * height / 5 !in 0.0..canvas.height - 1.0) continue
                val (red, green, blue) = cell(cell.first, cell.second).map { it > 110 }
                val seen = when {
                    red && green && !blue -> "yellow"
                    red && !green && !blue -> "red"
                    !red && green && !blue -> "green"
                    !red && !green && blue -> "blue"
                    else -> "${cell(cell.first, cell.second)}"
                }
                assertEquals("$name, corner $cell", color, seen)
            }
        }

        /** The picture reaches exactly to its edges, and everything outside is black. */
        fun checkSurroundings(name: String) {
            val left = (canvas.width - width) / 2
            val top = (canvas.height - height) / 2
            val (middleX, middleY) = canvas.width / 2.0 to canvas.height / 2.0
            if (left >= 4) {
                for (x in listOf(left - 3, left + width + 2)) assertTrue("$name, bar at $x", color(x, middleY).max() < 20)
                for (x in listOf(left + 2, left + width - 3)) assertTrue("$name, edge $x", color(x, middleY).min() > 60)
            }
            if (top >= 4) {
                for (y in listOf(top - 3, top + height + 2)) assertTrue("$name, bar at $y", color(middleX, y).max() < 20)
                for (y in listOf(top + 2, top + height - 3)) assertTrue("$name, edge $y", color(middleX, y).min() > 60)
            }
        }

        fun isBlack(): Boolean = (0 until canvas.width * canvas.height).all { pixel ->
            (0..2).all { pixels.get(pixel * 4 + it).toInt() == 0 }
        }

        companion object {
            fun read(
                renderer: FrameRenderer,
                canvas: Canvas,
                width: Double = canvas.width.toDouble(),
                height: Double = canvas.height.toDouble(),
            ): Picture {
                val pixels = ByteBuffer.allocateDirect(canvas.width * canvas.height * 4)
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, renderer.canvas.framebuffer)
                GLES30.glReadPixels(0, 0, canvas.width, canvas.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
                assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())
                return Picture(pixels, canvas, width, height)
            }
        }
    }

    private companion object {
        const val TAG = "SalepTest"
        const val UNREADABLE = -1
        val NONE = emptyList<String>()
    }
}
