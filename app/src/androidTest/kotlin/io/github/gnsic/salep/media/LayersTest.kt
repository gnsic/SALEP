// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.opengl.GLES30
import android.util.Log
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.core.Placement
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Draws several layers, and looks at the pixels. */
class LayersTest {
    private val root = File(Fixtures.context.cacheDir, "layers-test")
    private val canvas = Canvas(320, 180)
    private lateinit var egl: Egl
    private lateinit var renderer: FrameRenderer
    private lateinit var project: SavedProject

    @Before
    fun start() {
        root.deleteRecursively()
        egl = Egl()
        renderer = FrameRenderer(Fixtures.context)
        project = ProjectStore(root).create("Layers", Timebase.FPS_30, canvas)
    }

    @After
    fun stop() {
        project.close()
        renderer.close()
        egl.close()
        root.deleteRecursively()
    }

    private val newest: Clip get() = project.state.tracks.flatMap { it.clips }.maxBy { it.id }

    private fun addVideo(name: String = "cfr", frame: Long = 0): Clip {
        val info = VideoFile.open(Fixtures.context, Fixtures.uri(name)).use { it.read() }
        if (project.state.clips.isEmpty()) {
            project.import(info.toJson(), info.index, 0)
        } else {
            project.importToLayer(info.toJson(), info.index, frame)
        }
        return newest
    }

    /** A PNG file, which keeps every colour and transparency. */
    private fun png(name: String, width: Int, height: Int, color: (Int, Int) -> Int): Uri {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) for (x in 0 until width) bitmap.setPixel(x, y, color(x, y))
        val file = File(Fixtures.context.cacheDir, name)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Uri.fromFile(file)
    }

    private fun addImage(uri: Uri, scale: Int = 1_000_000): Clip {
        project.importToLayer(ImageFile.read(Fixtures.context, uri).toJson(), null, 0)
        project.apply(Command.setPlacement(newest.id, Placement(fills = false, 0, 0, scale)))
        return newest
    }

    private fun addText(text: Text): Clip {
        project.apply(Command.addText(text, 0))
        return newest
    }

    private fun words(text: String = "SALEP", font: Font = Font.BOLD, size: Int = 200_000, color: Int = 0xFFFFFF, align: Align = Align.CENTER) =
        Text(text, font, size, color, align)

    /** Red, green and blue of every pixel, from the top left. */
    private class Pixels(private val canvas: Canvas, private val bytes: ByteArray) {
        fun at(x: Int, y: Int): List<Int> =
            (0..2).map { bytes[((canvas.height - 1 - y) * canvas.width + x) * 4 + it].toInt() and 0xFF }

        fun places(wanted: (List<Int>) -> Boolean): List<Pair<Int, Int>> =
            (0 until canvas.height).flatMap { y -> (0 until canvas.width).map { it to y } }.filter { (x, y) -> wanted(at(x, y)) }

        fun toBytes() = bytes
    }

    private fun draw(frame: Long = 0, expected: Shown = Shown.PICTURE, with: FrameRenderer = renderer): Pixels {
        assertEquals("frame $frame: ${with.problem}", expected, with.draw(project, project.state, frame))
        return read(with)
    }

    private fun read(from: FrameRenderer): Pixels {
        val size = project.state.canvas
        val pixels = ByteBuffer.allocateDirect(size.width * size.height * 4)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, from.canvas.framebuffer)
        GLES30.glReadPixels(0, 0, size.width, size.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        assertEquals(GLES30.GL_NO_ERROR, GLES30.glGetError())
        return Pixels(size, ByteArray(pixels.capacity()).also(pixels::get))
    }

    @Test
    fun higherLayersAreInFront() {
        val video = addVideo()
        val plain = draw(5)
        val red = addImage(png("red.png", 32, 18) { _, _ -> Color.RED }, scale = 500_000)
        val both = draw(5)
        assertEquals("the image is in the middle", listOf(255, 0, 0), both.at(160, 90))
        assertEquals("the video is around it", plain.at(20, 20), both.at(20, 20))
        assertEquals("and begins at its edge", listOf(255, 0, 0) to plain.at(78, 90), both.at(81, 90) to both.at(78, 90))

        // The video covers everything that is below it.
        project.apply(Command.moveTrack(project.state.trackOf(video.id)!!.id, up = true))
        assertArrayEquals(plain.toBytes(), draw(5).toBytes())
        // Once it gets smaller, the image is there again.
        project.apply(Command.setPlacement(video.id, Placement(fills = false, 0, 0, 250_000)))
        assertEquals(listOf(255, 0, 0), draw(5).at(85, 90))
        assertEquals(red.start, project.state.clip(red.id)?.start)
    }

    /** Images have their colours multiplied by their transparency already. Doing it twice makes dark edges. */
    @Test
    fun transparentPicturesHaveNoDarkEdges() {
        addImage(png("white.png", 320, 180) { _, _ -> Color.WHITE })
        // A white disc whose edge fades out, twice as large as its pixels.
        addImage(
            png("disc.png", 160, 90) { x, y ->
                val far = Math.hypot(x - 80.0, y - 45.0)
                Color.argb(((40 - far) * 20).toInt().coerceIn(0, 255), 255, 255, 255)
            },
        )
        addText(words(size = 400_000))
        val darkest = draw().places { it.min() < 253 }
        assertEquals("white on white stays white", emptyList<Any>(), darkest)
    }

    @Test
    fun transparencyIsExact() {
        addImage(png("blue.png", 320, 180) { _, _ -> Color.rgb(0, 0, 200) })
        addImage(png("half.png", 320, 180) { _, _ -> Color.argb(128, 255, 100, 0) })
        val seen = draw().at(100, 100)
        // 128/255 of the upper colour and the rest of the lower one.
        for ((channel, wanted) in listOf(128, 50, 100).withIndex()) {
            assertTrue("$seen", abs(seen[channel] - wanted) <= 2)
        }
        // On nothing, what is below is black.
        project.apply(Command.deleteTrack(project.state.tracks[1].id))
        assertTrue(draw().at(100, 100).let { abs(it[0] - 128) <= 2 && it[2] <= 2 })
    }

    @Test
    fun textIsDrawnAsChosen() {
        addText(words("Left", color = 0x00FF00, align = Align.LEFT))
        fun change(text: Text): Pixels {
            project.apply(Command.setText(newest.id, text))
            return draw()
        }

        fun Pixels.letters() = places { it.max() > 128 }
        fun List<Pair<Int, Int>>.middle() = map { it.first }.average()

        val left = draw()
        assertTrue("only green", left.letters().isNotEmpty() && left.places { it[0] > 2 || it[2] > 2 }.isEmpty())
        val right = change(words("Left", align = Align.RIGHT)).letters()
        val middle = change(words("Left")).letters()
        assertTrue(left.letters().middle() < 80 && right.middle() > 240 && abs(middle.middle() - 160) < 8)
        assertTrue("in the middle of the height", abs(middle.map { it.second }.average() - 90) < 12)

        val large = change(words("Left", size = 400_000)).letters()
        assertTrue("${middle.size} and ${large.size}", large.size > middle.size * 3)
        val lines = change(words("Left\nLeft\nLeft")).letters()
        assertTrue(lines.minOf { it.second } < middle.minOf { it.second } - 20)

        val fonts = Font.entries.associateWith { change(words("Salep Rg", font = it)).toBytes().toList() }
        assertTrue("every font is different", fonts.values.toSet().size >= fonts.size - 1)
        Log.i("SalepTest", "this phone has ${fonts.values.toSet().size} of ${fonts.size} fonts")
    }

    /** Pinching must not move words to other lines. */
    @Test
    fun aLargerTextKeepsItsLines() {
        val text = addText(words("A few words that need more than one line", size = 150_000))
        fun rows(pixels: Pixels) = pixels.places { it.max() > 128 }.map { it.second }.let { it.max() - it.min() }
        val whole = rows(draw())
        project.apply(Command.setPlacement(text.id, Placement(fills = false, 0, 0, 500_000)))
        assertTrue("$whole and ${rows(draw())}", abs(rows(draw()) - whole / 2.0) <= 2)
        // Much larger than any picture that OpenGL could hold.
        project.apply(Command.setPlacement(text.id, Placement(fills = false, 0, 0, 100_000_000)))
        draw()
    }

    /** With fewer decoders than layers it is slower, but every picture is the same. */
    @Test
    fun oneDecoderIsEnoughForAllLayers() {
        addVideo("cfr")
        val second = addVideo("cfr", frame = 10)
        val third = addVideo("bframes", frame = 20)
        project.apply(Command.setPlacement(second.id, Placement(fills = false, 0, 0, 500_000)))
        project.apply(Command.setPlacement(third.id, Placement(fills = false, 300_000, 300_000, 300_000)))
        val frames = listOf(0L, 9L, 10L, 25L, 26L, 27L, 80L, 24L, 95L) + (28L..47L)
        val many = frames.map { draw(it).toBytes() }
        assertFalse(renderer.isSlow)
        assertEquals("the one in the middle shows its own frame", 15, number(160.0))
        for (limit in 1..2) {
            FrameRenderer(Fixtures.context, mostDecoders = limit).use { few ->
                frames.forEachIndexed { at, frame ->
                    assertSame("frame $frame with $limit decoders", many[at], draw(frame, with = few).toBytes())
                }
                draw(25, with = few)
                assertTrue("the preview says so", few.isSlow)
            }
        }
    }

    /** Says where the pictures differ, so that it is clear which layer is wrong. */
    private fun assertSame(name: String, expected: ByteArray, actual: ByteArray) {
        if (expected.contentEquals(actual)) return
        val (right, wrong) = Pixels(canvas, expected) to Pixels(canvas, actual)
        val places = (0 until canvas.height).flatMap { y -> (0 until canvas.width).map { it to y } }
            .filter { (x, y) -> right.at(x, y) != wrong.at(x, y) }
        val (xs, ys) = places.map { it.first } to places.map { it.second }
        val (x, y) = places.first()
        throw AssertionError(
            "$name: ${places.size} pixels from ${xs.min()}, ${ys.min()} to ${xs.max()}, ${ys.max()} differ. " +
                "At $x, $y it is ${wrong.at(x, y)} instead of ${right.at(x, y)}",
        )
    }

    /** What the second video shows at frame 25. It is half as large as the canvas. */
    private fun number(width: Double): Int {
        draw(25)
        return Picture.read(renderer, canvas, width, width * 9 / 16).number()
    }

    @Test
    fun aLayerThatIsGoneDoesNotHideTheOthers() {
        val image = png("gone.png", 32, 18) { _, _ -> Color.GREEN }
        addImage(png("here.png", 32, 18) { _, _ -> Color.RED })
        addImage(image, scale = 500_000)
        File(image.path!!).delete()
        assertEquals(listOf(255, 0, 0), draw(expected = Shown.MISSING).at(160, 90))
        assertEquals(VideoException.UNREADABLE, renderer.problem?.code)
    }

    @Test
    fun photosAreUprightAndNotTooLarge() {
        val file = File(Fixtures.context.cacheDir, "photo.jpg")
        val photo = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) for (x in 0 until 64) photo.setPixel(x, y, if (x < 32) Color.RED else Color.BLUE)
        file.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "${ExifInterface.ORIENTATION_ROTATE_90}")
            saveAttributes()
        }
        val info = ImageFile.read(Fixtures.context, Uri.fromFile(file)).toJson()
        assertEquals("image 32 64", listOf("kind", "width", "height").joinToString(" ") { info.getString(it) })
        addImage(Uri.fromFile(file))
        val seen = draw()
        assertTrue("red is on top", seen.at(160, 40).let { it[0] > 200 && it[2] < 60 })
        assertTrue("blue is below", seen.at(160, 140).let { it[2] > 200 && it[0] < 60 })
        assertEquals("nothing is beside it", listOf(0, 0, 0), seen.at(60, 90))

        val wide = png("wide.png", 6_000, 200) { _, _ -> Color.GREEN }
        assertEquals(6_000, ImageFile.read(Fixtures.context, wide).toJson().getInt("width"))
        assertEquals(4_096, ImageFile.decode(Fixtures.context, wide, 4_096).width)
        addImage(wide)
        assertEquals(listOf(0, 255, 0), draw().at(160, 90))
    }

    @Test
    fun filesWithoutAPictureAreRefused() {
        val text = File(Fixtures.context.cacheDir, "text.png").apply { writeText("This is not a picture.") }
        for (uri in listOf(Uri.fromFile(text), Uri.fromFile(File(root, "none.png")))) {
            val error = assertThrows(VideoException::class.java) { ImageFile.read(Fixtures.context, uri) }
            assertEquals(VideoException.UNREADABLE, error.code)
        }
    }

    /** While fingers move a picture, it is drawn exactly as it will be after they let go. */
    @Test
    fun aMovedPictureIsDrawnWhereItWillBe() {
        val video = addVideo()
        addImage(png("below.png", 32, 18) { _, _ -> Color.RED })
        project.apply(Command.moveTrack(project.state.trackOf(video.id)!!.id, up = true))
        val text = addText(words())
        for (clip in listOf(video, text)) {
            val before = draw(5).toBytes()
            val move = project.movePicture(clip, 5, Gesture(dx = 40 * 256, dy = -20 * 256, zoom = 600_000), threshold = 0)
            assertEquals(Shown.PICTURE, renderer.draw(project, project.state, 5, move))
            val moved = read(renderer).toBytes()
            assertFalse("nothing has moved", before.contentEquals(moved))
            project.apply(Command.setPlacement(clip.id, move.placement))
            assertArrayEquals(moved, draw(5).toBytes())
            assertNull(renderer.problem)
        }
    }
}
