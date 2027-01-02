// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Curve
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.FrameIndex
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.core.Placement
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.Property
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.core.TrackKind
import io.github.gnsic.salep.media.VideoFile.Companion.mime
import io.github.gnsic.salep.media.VideoFile.Companion.tracks
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exports projects, imports the result into a new project, and looks at every frame of it.
 *
 * `ExactFrameTest` proves that the renderer shows the right numbers. Here they have to survive.
 */
class ExportTest {
    private val context = Fixtures.context
    private val root = File(context.cacheDir, "export-test")
    private val store = ProjectStore(File(root, "projects"))
    private val target = File(root, "export.mp4")
    private lateinit var egl: Egl
    private lateinit var renderer: FrameRenderer

    @Before
    fun start() {
        root.deleteRecursively()
        root.mkdirs()
        egl = Egl()
        renderer = FrameRenderer(context)
    }

    @After
    fun stop() {
        renderer.close()
        egl.close()
        root.deleteRecursively()
    }

    private fun project(timebase: Timebase, canvas: Canvas, vararg videos: Uri): SavedProject =
        store.create("Export", timebase, canvas).also { project -> videos.forEach { import(project, it) } }

    private fun import(project: SavedProject, video: Uri) {
        val info = VideoFile.open(context, video).use { it.read() }
        project.import(info.toJson(), info.index, project.state.length)
    }

    /** Exports [project] on a thread of its own, because this one already has an OpenGL context. */
    private fun export(project: SavedProject, onFrame: (Long) -> Unit = {}): Boolean {
        var result: Result<Boolean>? = null
        Thread {
            result = runCatching {
                ExportFile(context, Uri.fromFile(target)).use { Exporter(context, project, project.state).run(it, onFrame) }
            }
        }.run {
            start()
            join()
        }
        return result!!.getOrThrow()
    }

    private fun numberAt(project: SavedProject, frame: Long): Int = when (val shown = renderer.draw(project, project.state, frame)) {
        Shown.PICTURE -> Picture.read(renderer, project.state.canvas).number()
        Shown.GAP -> GAP
        else -> throw AssertionError("frame $frame is $shown: ${renderer.problem?.message}")
    }

    private fun numbers(project: SavedProject): List<Int> = (0 until project.state.length).map { numberAt(project, it) }

    /** The file as the only clip of a project. Gaps are pictures now, so they have to be black ones. */
    private fun exported(project: SavedProject): SavedProject =
        project(project.state.timebase, project.state.canvas, Uri.fromFile(target))

    private fun exportedNumbers(again: SavedProject): List<Int> = (0 until again.state.length).map { frame ->
        assertEquals("frame $frame", Shown.PICTURE, renderer.draw(again, again.state, frame))
        // H.264 does not keep black exactly.
        Picture.read(renderer, again.state.canvas).let { if (it.isBlack(tolerance = 12)) GAP else it.number() }
    }

    private fun check(what: String, project: SavedProject) {
        val wanted = numbers(project)
        val started = System.nanoTime()
        assertTrue("$what: all sound is there", export(project))
        Log.i(TAG, "$what: exported ${wanted.size} frames in ${(System.nanoTime() - started) / 1_000_000} ms")

        // The file has one picture for every frame, at the time of that frame.
        val (num, den) = project.state.timebase.let { it.num.toLong() to it.den.toLong() }
        val times = VideoFile.open(context, Uri.fromFile(target)).use { it.read() }.index.times
        assertEquals("$what: pictures", wanted.size, times.size)
        val worst = times.indices.maxOf { abs(times[it] - it * den * 1_000_000 / num) }
        assertTrue("$what: a time is $worst µs off", worst <= 1)

        exported(project).use { again ->
            assertEquals("$what: length", project.state.length, again.state.length)
            val seen = exportedNumbers(again)
            assertEquals(what, emptyList<String>(), wanted.indices.filter { wanted[it] != seen[it] }.map { "frame $it shows ${seen[it]} instead of ${wanted[it]}" })
        }
    }

    @Test
    fun everyFrameIsExactAcrossCutsAndGaps() {
        val videos = listOf("cfr", "bframes", "vfr").map(Fixtures::uri).toTypedArray()
        project(Timebase.FPS_29_97, Canvas(320, 180), *videos).use { project ->
            fun cut(at: Long) = project.apply(Command.split(project.state.clipAt(at)!!.id, at))
            // A gap from 20 to 47, and cuts where parts of the media are missing.
            cut(20)
            cut(47)
            project.apply(Command.delete(project.state.clipAt(20)!!.id, closeGap = false))
            cut(100)
            cut(131)
            project.apply(Command.delete(project.state.clipAt(100)!!.id, closeGap = true))
            val seen = numbers(project)
            assertEquals(listOf(0, 19, GAP, GAP, 47), listOf(0, 19, 20, 46, 47).map { seen[it] })
            assertEquals("the end of the last clip", 89, seen.last())
            check("cuts and gaps", project)
        }
    }

    /** From 29.97 fps, so that no cut stays where it was. */
    @Test
    fun everyFrameIsExactAfterTheFrameRateChanges() {
        val videos = listOf("cfr", "bframes", "vfr").map(Fixtures::uri).toTypedArray()
        project(Timebase.FPS_29_97, Canvas(320, 180), *videos).use { project ->
            fun cut(at: Long) = project.apply(Command.split(project.state.clipAt(at)!!.id, at))
            cut(20)
            cut(47)
            project.apply(Command.delete(project.state.clipAt(20)!!.id, closeGap = false))
            cut(100)
            for ((timebase, from, to) in listOf(
                Triple(Timebase.FPS_60, 40, 94),
                Triple(Timebase.FPS_24, 16, 38),
                Triple(Timebase.FPS_23_976, 16, 38),
            )) {
                project.apply(Command.setTimebase(timebase))
                val seen = numbers(project)
                assertEquals("only the old gap is black", (from until to).toList(), seen.indices.filter { seen[it] == GAP })
                // A slower rate can leave out the last one.
                assertTrue("the first and the last frame: ${seen.first()}, ${seen.last()}", seen.first() == 0 && seen.last() in 88..89)
                check("changed to ${timebase.label} fps", project)
                project.undo()
            }
        }
    }

    /**
     * Left alone, Android's muxer makes frames of nearly the same length equal. At 59.94 fps, the
     * picture would then be 116 ms early after ten minutes. Short clips hardly show that.
     */
    @Test
    fun longExportsDoNotDrift() {
        fun format(clip: String, kind: String): MediaFormat = MediaExtractor().run {
            setDataSource(context, Fixtures.uri(clip), null)
            tracks().first { (_, format) -> format.mime.startsWith(kind) }.second.also { release() }
        }
        val (picture, sound) = format("cfr", "video/") to format("audio-late", "audio/")
        val data = ByteBuffer.allocateDirect(32)
        for (timebase in listOf(Timebase.FPS_23_976, Timebase.FPS_59_94)) {
            val (num, den) = timebase.num.toLong() to timebase.den.toLong()
            val times = LongArray((600 * num / den).toInt()) { it * den * 1_000_000 / num }
            ExportFile(context, Uri.fromFile(target)).use { file ->
                file.clear()
                Mp4Writer(file.descriptor, rotation = 0, timebase).use { writer ->
                    writer.setFormat(Mp4Writer.Track.PICTURE, picture)
                    writer.setFormat(Mp4Writer.Track.SOUND, sound)
                    writer.write(Mp4Writer.Track.SOUND, data, 0, 32, 0, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    for (time in times) writer.write(Mp4Writer.Track.PICTURE, data, 0, 32, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    writer.finish()
                }
                file.finish()
            }
            val stored = VideoFile.open(context, Uri.fromFile(target)).use { it.read() }.index.times
            assertEquals(times.size, stored.size)
            val worst = times.indices.maxOf { abs(stored[it] - times[it]) }
            assertTrue("${timebase.label} fps: a time is $worst µs off", worst <= 1)
        }
    }

    @Test
    fun everyFrameRateIsExact() {
        for (timebase in listOf(Timebase.FPS_23_976, Timebase.FPS_25, Timebase.FPS_60)) {
            project(timebase, Canvas(320, 180), Fixtures.uri("bframes")).use { check("${timebase.label} fps", it) }
        }
    }

    /** The encoder of the Android 10 emulator only takes 1080 × 1920 on its side. */
    @Test
    fun portraitIsExactAndUpright() {
        val canvas = Canvas(1080, 1920)
        project(Timebase.FPS_30, canvas, Fixtures.uri("rot90")).use { project ->
            check("portrait", project)
            exported(project).use { again ->
                val turn = again.state.assets.single().rotation
                assertEquals(VideoEncoders.encodingFor(canvas)!!.isTurned, turn == 90)
                Log.i(TAG, "portrait: the file is turned by $turn degrees")
                for (frame in listOf(0L, 9L)) {
                    assertEquals(Shown.PICTURE, renderer.draw(again, again.state, frame))
                    val picture = Picture.read(renderer, canvas)
                    assertEquals(frame.toInt(), picture.number())
                    picture.checkCorners("frame $frame")
                }
            }
        }
    }

    /**
     * Reads the pixels of the file without OpenGL. The emulators' OpenGL takes every video for BT.601,
     * so there, a file with the wrong label can look right, and the right one wrong.
     */
    @Test
    fun colorsAreWhatTheFileSays() {
        project(Timebase.FPS_30, Canvas(640, 360), Fixtures.uri("cfr")).use { project ->
            assertEquals(Shown.PICTURE, renderer.draw(project, project.state, 45))
            val wanted = Picture.read(renderer, project.state.canvas).cells()
            export(project)
            val standard = VideoFile.open(context, Uri.fromFile(target)).use { it.format.getInteger(MediaFormat.KEY_COLOR_STANDARD) }
            // How much red and blue count for the brightness.
            val (red, blue) = if (standard == MediaFormat.COLOR_STANDARD_BT709) 0.2126 to 0.0722 else 0.299 to 0.114
            val seen = storedCells(frame = 45).map { (y, u, v) ->
                val light = (y - 16) * 255 / 219.0
                val r = light + (v - 128) * 255 / 224.0 * 2 * (1 - red)
                val b = light + (u - 128) * 255 / 224.0 * 2 * (1 - blue)
                listOf(r, (light - red * r - blue * b) / (1 - red - blue), b).map { it.toInt().coerceIn(0, 255) }
            }
            val worst = wanted.indices.maxOf { cell -> (0..2).maxOf { abs(wanted[cell][it] - seen[cell][it]) } }
            Log.i(TAG, "colours: the file says standard $standard, and with that they differ by up to $worst of 255")
            assertTrue("$wanted became $seen", worst <= 6)
        }
    }

    /** The brightness and the two colour values in the middle of every cell, as they are in the file. */
    private fun storedCells(frame: Int): List<List<Int>> = VideoFile.open(context, Uri.fromFile(target)).use { file ->
        val codec = MediaCodec.createByCodecName(file.decoder)
        try {
            file.format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            codec.configure(file.format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var next = 0
            var held = -1
            while (true) {
                val input = codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val size = file.extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    codec.queueInputBuffer(input, 0, maxOf(size, 0), file.extractor.sampleTime, if (size < 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    file.extractor.advance()
                }
                val output = codec.dequeueOutputBuffer(info, 5_000)
                if (output < 0) continue
                // A picture is only finished when the next one comes.
                if (held >= 0) break
                if (next++ == frame) held = output else codec.releaseOutputBuffer(output, false)
            }
            val image = codec.getOutputImage(held)!!
            val (width, height) = image.cropRect.let { it.width() to it.height() }
            (0..4).flatMap { row ->
                (0..7).map { column ->
                    val (x, y) = (column * 2 + 1) * width / 16 to (row * 2 + 1) * height / 10
                    image.planes.mapIndexed { at, plane ->
                        val half = if (at == 0) 1 else 2
                        plane.buffer.get(y / half * plane.rowStride + x / half * plane.pixelStride).toInt() and 0xFF
                    }
                }
            }
        } finally {
            codec.release()
        }
    }

    @Test
    fun aSingleFrameCanBeExported() {
        project(Timebase.FPS_30, Canvas(320, 180), Fixtures.uri("cfr")).use { project ->
            project.apply(Command.split(project.state.clips[0].id, 1))
            project.apply(Command.delete(project.state.clips[1].id, closeGap = false))
            assertEquals(1, project.state.length)
            check("one frame", project)
        }
    }

    /** The left channel of everything that is heard. */
    private fun sound(project: SavedProject): IntArray = SoundRenderer(context).use { sound ->
        val all = IntArray(project.sampleAt(project.state.length).toInt())
        for (frame in 0 until project.state.length) {
            val count = sound.render(project, project.state, frame)
            val start = project.sampleAt(frame).toInt()
            for (at in 0 until count) all[start + at] = sound.samples[at * 2].toInt()
        }
        assertFalse(sound.isMissingSound)
        all
    }

    /**
     * The picture of `cfr` with clicks at [clicks], made with the phone's own encoder. Where exactly
     * they end up in this file does not matter, because both sides of the comparison start from it.
     */
    private fun clickTrack(clicks: List<Int>): Uri {
        val pcm = ByteBuffer.allocate(48_000 * 3 * 4).order(ByteOrder.nativeOrder())
        for (click in clicks) for (channel in 0..1) pcm.putShort((click * 2 + channel) * 2, 20_000)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
        val file = File(root, "clicks.mp4")
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val video = MediaExtractor().apply { setDataSource(context, Fixtures.uri("cfr"), null) }
        video.selectTrack(0)
        val videoTrack = muxer.addTrack(video.getTrackFormat(0))
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val info = MediaCodec.BufferInfo()
        var audioTrack = -1
        var packets = 0L
        var sent = 0
        while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
            val input = if (sent < 0) -1 else encoder.dequeueInputBuffer(0)
            if (input >= 0) {
                val buffer = encoder.getInputBuffer(input)!!
                val size = minOf(buffer.capacity(), 4096, pcm.capacity() - sent)
                pcm.position(sent).limit(sent + size)
                buffer.put(pcm)
                encoder.queueInputBuffer(
                    input, 0, size, sent / 4 * 1_000_000L / 48_000, if (size == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                )
                sent = if (size == 0) -1 else sent + size
            }
            val output = encoder.dequeueOutputBuffer(info, 5_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                audioTrack = muxer.addTrack(encoder.outputFormat)
                muxer.start()
            }
            if (output < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                info.presentationTimeUs = packets++ * 1024 * 1_000_000 / 48_000
                muxer.writeSampleData(audioTrack, encoder.getOutputBuffer(output)!!, info)
            }
            encoder.releaseOutputBuffer(output, false)
        }
        encoder.release()
        val sample = ByteBuffer.allocate(1 shl 20)
        while (true) {
            val size = video.readSampleData(sample, 0)
            if (size < 0) break
            info.set(0, size, video.sampleTime, if (video.sampleFlags and 1 != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(videoTrack, sample, info)
            video.advance()
        }
        video.release()
        muxer.stop()
        muxer.release()
        return Uri.fromFile(file)
    }

    private fun IntArray.loudest(near: Int): Int = (near - 400..near + 400).maxBy { abs(this[it]) }

    /** An encoder puts a silent start in front of the sound. In the file it may not be there any more. */
    @Test
    fun clicksAreWhereTheyWereInThePreview() {
        // At different places in the encoder's blocks of 1024 samples.
        val clicks = listOf(9_000, 23_456, 48_000, 60_001, 77_777, 96_511, 120_320)
        project(Timebase.FPS_29_97, Canvas(320, 180), clickTrack(clicks)).use { project ->
            // A cut leaves the sound alone, and after a gap it has to fit again.
            project.apply(Command.split(project.state.clips[0].id, 32))
            val before = sound(project)
            // The file says nothing about the encoder's delay, so the preview plays it too.
            val late = (0..8_192).maxBy { delay -> clicks.sumOf { abs(before[it + delay]) } }
            Log.i(TAG, "the phone's AAC encoder delays sound by $late samples")
            export(project)
            val after = exported(project).use(::sound)
            val moved = clicks.map { after.loudest(it + late) - before.loudest(it + late) }
            assertEquals("samples that each click is late", clicks.map { 0 }, moved)
            for (click in clicks) assertTrue("the click is loud", abs(after.loudest(click + late).let(after::get)) > 8_000)
        }
    }

    @Test
    fun soundStaysTheSameToTheEnd() {
        for (clip in listOf("audio-late", "audio-early")) {
            project(Timebase.FPS_29_97, Canvas(320, 180), Fixtures.uri(clip)).use { project ->
                val before = sound(project)
                export(project)
                val after = exported(project).use(::sound)
                assertEquals(before.size, after.size)
                // The first block fades in, because there is nothing before it that a decoder could use.
                val range = 1024 until before.size
                val wrong = range.sumOf { (after[it] - before[it]).toDouble().let { error -> error * error } }
                val share = wrong / range.sumOf { before[it].toDouble() * before[it] }
                Log.i(TAG, "$clip: AAC changes $share of the sound")
                assertTrue("$clip: $share", share < 0.01)
                // Sound that went on after the picture would make the file longer than the project.
                val blocks = MediaExtractor().run {
                    setDataSource(target.path)
                    selectTrack(tracks().single { (_, format) -> format.mime.startsWith("audio/") }.first)
                    generateSequence(1) { if (advance()) it + 1 else null }.last().also { release() }
                }
                assertEquals("blocks of sound", (before.size + 1023) / 1024, blocks)
            }
        }
    }

    private fun png(): Uri {
        val bitmap = Bitmap.createBitmap(80, 72, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.argb(200, 255, 0, 0)) }
        val file = File(root, "logo.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Uri.fromFile(file)
    }

    /** One clip on a new layer of each kind, over a video that fills the canvas. */
    private fun layered(sound: Uri): SavedProject = project(Timebase.FPS_30, Canvas(640, 360), Fixtures.uri("cfr")).also { project ->
        fun newest() = project.state.tracks.flatMap { it.clips }.maxBy { it.id }.id
        fun place(x: Int, y: Int, scale: Int) = project.apply(Command.setPlacement(newest(), Placement(fills = false, x, y, scale)))
        val video = VideoFile.open(context, Fixtures.uri("bframes")).use { it.read() }
        project.importToLayer(video.toJson(), video.index, 7)
        place(0, 0, 500_000)
        project.importToLayer(ImageFile.read(context, png()).toJson(), null, 20)
        place(-400_000, 0, 200_000)
        project.apply(Command.addText(Text("Words", Font.BOLD, 150_000, 0xFFFFFF, Align.CENTER), 30))
        place(0, 400_000, 1_000_000)
        project.importToLayer(SoundFile.read(context, sound).toJson(), null, 11)
    }

    @Test
    fun everyLayerIsExactInTheFile() {
        layered(Fixtures.file("song.m4a")).use { project ->
            val canvas = project.state.canvas

            /** The number of the small video, and the colours of everything. */
            fun look(of: SavedProject, frame: Long): Pair<Int, List<List<Int>>> {
                assertEquals("frame $frame", Shown.PICTURE, renderer.draw(of, of.state, frame))
                val number = Picture.read(renderer, canvas, canvas.width / 2.0, canvas.height / 2.0).number()
                return number to Picture.read(renderer, canvas).blocks()
            }

            val frames = 0 until project.state.length
            val before = frames.map { look(project, it) }
            assertEquals("the small video", (0..50).toList(), before.subList(7, 58).map { it.first })
            assertTrue("all sound is there", export(project))
            exported(project).use { again ->
                assertEquals(project.state.length, again.state.length)
                val after = frames.map { look(again, it) }
                // Another number in the large video would make whole blocks white instead of black.
                val apart = before.indices.map { frame ->
                    before[frame].second.zip(after[frame].second).maxOf { (a, b) -> (0..2).maxOf { abs(a[it] - b[it]) } }
                }
                Log.i(TAG, "layers: the file differs by up to ${apart.max()} of 255")
                assertEquals("the small video", before.subList(7, 90).map { it.first }, after.subList(7, 90).map { it.first })
                assertEquals("frames that look different", emptyList<Int>(), apart.indices.filter { apart[it] > 60 })
            }
        }
    }

    /** The image moves by a whole block in every frame, so a file that is one frame late looks different. */
    @Test
    fun movingLayersAreExactInTheFile() {
        layered(Fixtures.file("song.m4a")).use { project ->
            val canvas = project.state.canvas
            fun move(clip: Clip, from: Long, to: Long, gesture: Gesture, curve: Curve) {
                for (property in Property.entries) project.apply(Command.addKey(clip.id, from, property))
                project.apply(Command.drop(project.movePicture(clip, to, gesture, threshold = 0)))
                // What is the same at the end has only one key, and so nowhere to go.
                val changing = Property.entries.filter { project.keyInfo(clip.id, it, from).curve != null }
                for (property in changing) project.apply(Command.setCurve(clip.id, from, property, curve))
            }
            val clips = project.state.tracks.associate { it.kind to it.clips.first() }
            val (image, text) = clips.getValue(TrackKind.IMAGE) to clips.getValue(TrackKind.TEXT)
            move(project.state.clips.single(), 10, 80, Gesture(5_000, -9_000, 600_000, 180_000), Curve.Bezier(420, 0, 580, 1_000))
            move(image, 20, 34, Gesture(14 * 40 * 256, 0, turn = 90_000), Curve.Linear)
            move(text, 30, 60, Gesture(0, -20_000, 2_000_000, -30_000), Curve.Bezier(340, 1_560, 640, 1_000))

            fun look(of: SavedProject, frame: Long): List<List<Int>> {
                assertEquals("frame $frame", Shown.PICTURE, renderer.draw(of, of.state, frame))
                return Picture.read(renderer, canvas).blocks()
            }

            fun apart(a: List<List<Int>>, b: List<List<Int>>) = a.zip(b).maxOf { (one, other) -> (0..2).maxOf { abs(one[it] - other[it]) } }

            val frames = 0 until project.state.length
            val before = frames.map { look(project, it) }
            for (frame in 20..33) assertTrue("frame $frame is like the next one", apart(before[frame], before[frame + 1]) > 60)
            assertTrue("all sound is there", export(project))
            exported(project).use { again ->
                assertEquals(project.state.length, again.state.length)
                val apart = frames.map { apart(before[it.toInt()], look(again, it)) }
                Log.i(TAG, "moving layers: the file differs by up to ${apart.max()} of 255")
                assertEquals("frames that look different", emptyList<Int>(), apart.indices.filter { apart[it] > 40 })
            }
        }
    }

    @Test
    fun soundOfTwoLayersStaysTogether() {
        // Left and right in turns. Each click is in another file.
        fun clicks(name: String, at: Int) = Fixtures.wav(name, ShortArray(96_000) { if (it / 2 == at) 20_000 else 0 })
        layered(clicks("one.wav", 10_000)).use { project ->
            project.importToLayer(SoundFile.read(context, clicks("two.wav", 30_001)).toJson(), null, 40)
            val wanted = listOf(project.sampleAt(11) + 10_000, project.sampleAt(40) + 30_001).map { it.toInt() }
            val before = sound(project)
            assertEquals(wanted, before.indices.filter { before[it] != 0 })
            export(project)
            val after = exported(project).use(::sound)
            assertEquals(wanted, wanted.map { after.loudest(it) })
        }
    }

    /** Also when it is not on the lowest layer, or not a video. */
    @Test
    fun aMissingLayerIsNoticedFirst() {
        for ((name, frame) in listOf("song.m4a" to 11L, "bframes.mp4" to 7L, "logo.png" to 20L)) {
            layered(Fixtures.file("song.m4a")).use { project ->
                val asset = project.state.assets.single { it.name == name }
                File(Uri.parse(asset.uri).path!!).delete()
                val error = assertThrows(ExportException::class.java) { export(project) { throw AssertionError("It started") } }
                assertEquals(name, ExportException.MISSING to frame, error.code to error.frame)
            }
        }
    }

    @Test
    fun cancellingStopsAtOnce() {
        project(Timebase.FPS_30, Canvas(320, 180), Fixtures.uri("cfr")).use { project ->
            var last = 0L
            assertThrows(CancellationException::class.java) {
                export(project) {
                    last = it
                    if (it == 7L) throw CancellationException("Enough")
                }
            }
            assertEquals(7L, last)
            // Everything was put away, so the next one works.
            check("after cancelling", project)
        }
    }

    @Test
    fun anOlderFileIsReplacedCompletely() {
        target.writeBytes(ByteArray(5_000_000) { 7 })
        project(Timebase.FPS_30, Canvas(320, 180), Fixtures.uri("rot180")).use { check("replaced", it) }
        assertTrue("nothing is left of the old file", target.length() < 1_000_000)
    }

    @Test
    fun aVideoOfTheProjectIsNeverOverwritten() {
        Fixtures.uri("cfr").path!!.let(::File).copyTo(target)
        val before = target.readBytes()
        project(Timebase.FPS_30, Canvas(320, 180), Uri.fromFile(target)).use { project ->
            val error = assertThrows(ExportException::class.java) { export(project) }
            assertEquals(ExportException.SOURCE, error.code)
        }
        assertTrue(before.contentEquals(target.readBytes()))
    }

    /** It is better to know this at the start than after half an hour. */
    @Test
    fun aMissingVideoIsNoticedFirst() {
        project(Timebase.FPS_30, Canvas(320, 180), Fixtures.uri("cfr"), Fixtures.uri("rot180")).use { project ->
            File(Fixtures.uri("rot180").path!!).delete()
            val error = assertThrows(ExportException::class.java) { export(project) { throw AssertionError("It started") } }
            assertEquals(ExportException.MISSING to 90L, error.code to error.frame)
        }
    }

    @Test
    fun aFrameThatCannotBeShownIsNotReplaced() {
        store.create("Wrong", Timebase.FPS_30, Canvas(320, 180)).use { project ->
            val info = VideoFile.open(context, Fixtures.uri("cfr")).use { it.read() }
            val moved = info.index.times.map { if (it in 400_000..500_000) it + 1_000 else it }.toLongArray()
            project.import(info.toJson(), FrameIndex(moved, info.index.keyTimes), 0)
            val error = assertThrows(ExportException::class.java) { export(project) }
            assertEquals(ExportException.MISSING to 12L, error.code to error.frame)
        }
    }

    private companion object {
        const val TAG = "SalepTest"
        const val GAP = -2
    }
}
