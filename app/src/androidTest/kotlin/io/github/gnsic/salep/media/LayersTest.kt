// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.media.ExifInterface
import android.net.Uri
import android.opengl.GLES30
import android.util.Log
import android.view.Surface
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Curve
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.core.Placement
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.Property
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Timebase
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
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

    private fun place(clip: Clip, scale: Int = 1_000_000, angle: Int = 0, x: Int = 0, y: Int = 0) {
        project.apply(Command.setPlacement(clip.id, Placement(fills = false, x, y, scale, angle)))
    }

    /** Keeps the picture as it is there, and lets [change] set it at another frame. */
    private fun animate(clip: Clip, from: Long, to: Long, vararg properties: Property, gesture: Gesture, curve: Curve) {
        for (property in properties) project.apply(Command.addKey(clip.id, from, property))
        project.apply(Command.drop(project.movePicture(clip, to, gesture, threshold = 0)))
        for (property in properties) project.apply(Command.setCurve(clip.id, from, property, curve))
    }

    private fun near(a: List<Int>, b: List<Int>, most: Int) = (0..2).all { abs(a[it] - b[it]) <= most }

    /** At half turns and quarter turns, every pixel has to be one of the upright picture. */
    @Test
    fun turnedPicturesAreTheSamePicture() {
        val video = addVideo()
        val upright = draw(5)
        place(video, angle = 180_000)
        val turned = draw(5)
        // The corners have different colours, so a mirrored picture would not pass. The rows below the
        // picture in the decoder's memory must not show at its edge.
        val wrong = upright.places { true }.filter { (x, y) -> !near(upright.at(x, y), turned.at(319 - x, 179 - y), 2) }
        assertEquals("half a turn", emptyList<Any>(), wrong)
        place(video, angle = 360_000)
        assertTrue("a whole turn", draw(5).let { all -> upright.places { true }.all { (x, y) -> near(upright.at(x, y), all.at(x, y), 2) } })

        project.apply(Command.delete(video.id, closeGap = false))
        val flag = addImage(png("flag.png", 64, 32) { x, y -> if (x < 32) Color.RED else if (y < 16) Color.GREEN else Color.BLUE })
        place(flag, scale = 200_000, angle = 90_000)
        val seen = draw()
        assertEquals("its left side is on top", listOf(255, 0, 0), seen.at(160, 70))
        assertEquals("its top is on the right", listOf(0, 255, 0) to listOf(0, 0, 255), seen.at(170, 110) to seen.at(150, 110))
        assertEquals("32 by 64 pixels", 32 * 64, seen.places { it.max() > 128 }.size)
    }

    /** The edge fades over one pixel, and nowhere else. */
    @Test
    fun onlyTurnedAndMovingEdgesAreSoft() {
        val white = addImage(png("white.png", 320, 180) { _, _ -> Color.WHITE })
        fun grey(pixels: Pixels) = pixels.places { it[0] in 1..254 }
        place(white, scale = 500_000, x = 3_000)
        assertEquals("a picture between two pixels is sharp", emptyList<Any>(), grey(draw()))

        place(white, scale = 500_000, angle = 45_000)
        val turned = draw()
        for ((x, y) in turned.places { true }) {
            val (right, down) = x + 0.5 - 160 to y + 0.5 - 90
            // How far it is from the nearest edge, measured along the sides of the picture.
            val inside = minOf(80 - abs(right + down) * sqrt(0.5), 45 - abs(down - right) * sqrt(0.5))
            if (inside > 0.5) assertEquals("$x, $y", 255, turned.at(x, y)[0])
            if (inside < -0.5) assertEquals("$x, $y", 0, turned.at(x, y)[0])
        }
        // 160 by 90 pixels, however they are cut.
        val area = turned.places { it[0] > 0 }.sumOf { (x, y) -> turned.at(x, y)[0] } / 255.0
        assertEquals("the area", 160.0 * 90, area, 40.0)
        assertTrue("the edge is soft", grey(turned).size in 400..1_100)

        // A picture that moves has soft edges all the time, so that it doesn't jump from pixel to pixel.
        place(white, scale = 500_000)
        animate(white, 0, 30, Property.POSITION, gesture = Gesture(dx = 30 * 64, dy = 0), curve = Curve.Linear)
        assertEquals("on whole pixels", emptyList<Any>(), grey(draw(0)))
        for (frame in 1L..4L) {
            val part = (frame * 64).toInt()
            assertTrue("a quarter of a pixel in every frame", near(List(3) { 255 - if (part == 256) 255 else part }, draw(frame).at(80, 90), 3))
            assertTrue(near(List(3) { minOf(part, 255) }, draw(frame).at(240, 90), 3))
        }
    }

    /**
     * Where a soft video ends, there is nothing but the video and what is below it: no rows from the
     * decoder's memory, and nothing darker than both. The next video is not blended at all.
     */
    @Test
    fun softVideosLeaveNoTraces() {
        val video = addVideo()
        val yellow = draw(5).at(310, 170)
        addImage(png("white.png", 320, 180) { _, _ -> Color.WHITE })
        project.apply(Command.moveTrack(project.state.trackOf(video.id)!!.id, up = true))
        place(video, scale = 500_000, angle = 30_000)
        val seen = draw(5)
        assertFalse("blending is off again", GLES30.glIsEnabled(GLES30.GL_BLEND))
        // The lower right corner, 80 pixels to the right and 45 down before the turn.
        val (x, y) = (160 + 80 * 0.8660 - 45 * 0.5).toInt() to (90 + 80 * 0.5 + 45 * 0.8660).toInt()
        for (down in -8..8) for (right in -8..8) {
            val color = seen.at(x + right, y + down)
            assertTrue("$color at $right, $down", (0..2).all { color[it] >= yellow[it] - 30 })
        }

        val second = addVideo("bframes")
        place(second, scale = 400_000)
        val both = draw(5)
        project.apply(Command.delete(video.id, closeGap = false))
        val alone = draw(5)
        for ((right, down) in both.places { true }.filter { (x, y) -> x in 98..221 && y in 56..123 }) {
            assertEquals("the sharp video at $right, $down", alone.at(right, down), both.at(right, down))
        }
    }

    /** Some decoders keep a picture in a larger memory. What is around it there must not show at an edge. */
    @Test
    fun softEdgesShowNothingFromOutsideThePicture() {
        val names = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }
        val memory = SurfaceTexture(names[0]).apply { setDefaultBufferSize(64, 64) }
        val surface = Surface(memory)
        // White with black all around it.
        surface.lockCanvas(null).let { paper ->
            paper.drawColor(Color.BLACK)
            paper.drawRect(16f, 16f, 48f, 48f, Paint().apply { color = Color.WHITE })
            surface.unlockCanvasAndPost(paper)
        }
        memory.updateTexImage()
        // As Android does it, one pixel less than the picture on every side.
        val (part, from) = 30 / 64f to 17 / 64f
        val crop = floatArrayOf(part, 0f, 0f, 0f, 0f, part, 0f, 0f, 0f, 0f, 1f, 0f, from, from, 0f, 1f)
        renderer.canvas.begin(canvas)
        GLES30.glClearColor(1f, 1f, 1f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val spot = CanvasRenderer.Spot()
        val (sin, cos) = (1L shl 29) to 929_887_697L
        // So small that half a pixel of the canvas is several pixels in that memory.
        for (at in 0..9) {
            spot.around(x = (20L + 25 * at) * 256 + 25 * at, y = 80 * 256, width = 8 * 256, height = 8 * 256, sin, cos)
            renderer.canvas.drawSoft(names[0], crop, 90 * (at % 4), spot)
        }
        assertEquals("only white", emptyList<Any>(), read(renderer).places { it.min() < 253 })
        surface.release()
        memory.release()
        GLES30.glDeleteTextures(1, names, 0)
    }

    /** A moving text is written once, never larger than a texture can be, and then made larger. */
    @Test
    fun movingTextsStaySmallAndSmooth() {
        val text = addText(words("Two lines of words", size = 200_000))
        fun rows(pixels: Pixels) = pixels.places { it.max() > 128 }.map { it.second }.let { it.max() - it.min() }
        val before = draw()
        place(text, scale = 500_000)
        val half = rows(draw())
        place(text)
        animate(text, 0, 20, Property.SCALE, gesture = Gesture(0, 0, zoom = 500_000), curve = Curve.Linear)
        assertEquals("the same size as before", rows(before).toDouble(), rows(draw(0)).toDouble(), 2.0)
        assertEquals("half as large", half.toDouble(), rows(draw(20)).toDouble(), 2.0)
        val sizes = (0L..20L).map { rows(draw(it)) }
        assertTrue("$sizes", sizes.zipWithNext().all { (a, b) -> a - b in -1..6 })

        // The largest picture there is, with a curve that goes beyond it.
        animate(text, 20, 40, Property.SCALE, gesture = Gesture(0, 0, zoom = 200_000_000), curve = Curve.Bezier(340, 1_560, 640, 1_000))
        for (frame in listOf(20L, 25L, 32L, 40L)) draw(frame)
        assertNull(renderer.problem)
        assertEquals("the largest text is still small enough", half.toDouble(), rows(draw(20)).toDouble(), 3.0)
    }

    /**
     * Preview jumps, and an export goes from frame to frame with a renderer of its own. Both have to draw
     * the same pixels, whatever was drawn before.
     */
    @Test
    fun animatedFramesDependOnNothingElse() {
        val video = addVideo()
        val smooth = Curve.Bezier(420, 0, 580, 1_000)
        animate(video, 0, 40, Property.POSITION, Property.SCALE, Property.ANGLE, gesture = Gesture(9_000, -5_000, 600_000, 75_000), curve = smooth)
        val image = addImage(png("disc.png", 90, 90) { x, y -> if (Math.hypot(x - 45.0, y - 45.0) < 45) Color.RED else 0 }, scale = 400_000)
        animate(image, 5, 35, Property.POSITION, Property.ANGLE, gesture = Gesture(-20_000, 3_000, turn = 720_000), curve = Curve.Bezier(340, 1_560, 640, 1_000))
        val text = addText(words())
        // While it is still, it is written in the same size, but for whole pixels.
        draw(0)
        animate(text, 0, 30, Property.POSITION, Property.ANGLE, gesture = Gesture(0, 9_000, turn = -20_000), curve = smooth)
        val frames = 0L..45L
        val inOrder = FrameRenderer(Fixtures.context).use { export -> frames.map { draw(it, with = export).toBytes() } }
        assertTrue("it moves", inOrder.zipWithNext().take(30).none { (a, b) -> a.contentEquals(b) })
        for (frame in frames.shuffled(Random(7))) assertSame("frame $frame", inOrder[frame.toInt()], draw(frame).toBytes())
    }
}
