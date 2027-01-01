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
            project.import(info.toJson(), info.index, 0)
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
            project.import(info.toJson(), FrameIndex(moved, info.index.keyTimes), 0)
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

    private companion object {
        const val TAG = "SalepTest"
        val NONE = emptyList<String>()
    }
}
