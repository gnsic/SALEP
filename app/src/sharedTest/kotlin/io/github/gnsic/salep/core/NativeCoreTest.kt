// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import io.github.gnsic.salep.BuildConfig
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Calls every function in [NativeCore] with the real Rust library.
 *
 * The same file runs on this computer's JVM and on Android, so it uses no Android classes.
 */
class NativeCoreTest {
    private val opened = mutableListOf<Long>()

    @After
    fun closeProjects() = opened.forEach(NativeCore::projectClose)

    /** A 25 fps project: one frame is 40,000 µs and 1,920 samples. */
    private fun create(name: String = "Test"): Long =
        NativeCore.projectCreate(name, 25, 1, 1080, 1920).also(opened::add)

    private fun open(json: ByteArray): Long = NativeCore.projectOpen(json).also(opened::add)

    /** Ten frames of sideways video starting at 1,000 µs, with audio 20,000 µs later. */
    private val meta =
        """{"uri":"content://1","name":"a.mp4","durationUs":400000,"audioOriginUs":21000,""" +
            """"width":1920,"height":1080,"rotation":90}"""

    /** What sines and cosines count in. */
    private val one = 1L shl 30

    /** In decoding order, which differs from display order when a file has B-frames. */
    private val timestamps = longArrayOf(0, 3, 1, 2, 4, 5, 9, 7, 6, 8).map { it * 40_000 + 1_000 }.toLongArray()

    private fun Long.addAsset(track: Long = NativeCore.NONE, frame: Long = 0): Long =
        NativeCore.assetAdd(this, meta.encodeToByteArray(), timestamps, track, frame)

    private fun Long.apply(command: String): String =
        NativeCore.apply(this, command.encodeToByteArray()).decodeToString()

    private fun Long.snapshot(): String = NativeCore.snapshot(this).decodeToString()

    /** Track 1, asset 2, and clip 3 on frames 5 to 9, starting at the third source frame. */
    private fun edited(): Long = create().also {
        assertEquals(2, it.addAsset())
        it.apply("""{"type":"insertClip","track":1,"asset":2,"start":5,"length":5,"sourceIn":2}""")
    }

    private fun assertFails(code: String, call: () -> Unit) {
        val error = assertThrows(SalepCoreException::class.java) { call() }
        assertEquals(code, error.code)
        assertTrue("no message for $code", !error.message.isNullOrBlank())
    }

    @Test
    fun coreVersionMatchesTheApp() {
        assertEquals(BuildConfig.VERSION_NAME, NativeCore.coreVersion())
    }

    @Test
    fun aNewProjectHasTheExpectedFile() {
        val expected = """
            {
              "schemaVersion": 1,
              "name": "Test",
              "timebase": {
                "num": 25,
                "den": 1
              },
              "canvas": {
                "width": 1080,
                "height": 1920
              },
              "nextId": 2,
              "assets": [],
              "tracks": [
                {
                  "id": 1,
                  "kind": "video",
                  "clips": []
                }
              ]
            }

        """.trimIndent()
        assertEquals(expected, NativeCore.projectSerialize(create()).decodeToString())
    }

    @Test
    fun textSurvivesTheBridge() {
        // Emoji and U+0000 are stored differently in JNI strings and in UTF-8.
        val name = "Café 日本 🎬"
        assertTrue(""""name":"$name"""" in create(name).snapshot())
        assertFails("invalidName") { create("a\u0000b") }

        val project = create()
        assertTrue(""""name":"$name"""" in project.apply("""{"type":"rename","name":"$name"}"""))
        val json = NativeCore.projectSerialize(project)
        assertArrayEquals(json, NativeCore.projectSerialize(open(json)))
    }

    @Test
    fun onlySupportedFrameRatesAreAccepted() {
        for (rate in Timebase.entries) {
            val project = NativeCore.projectCreate("Test", rate.num, rate.den, 1920, 1080).also(opened::add)
            assertTrue(""""timebase":{"num":${rate.num},"den":${rate.den}}""" in project.snapshot())
        }
        assertEquals(8, Timebase.entries.size)
        for ((num, den) in listOf(12 to 1, 0 to 0, -25 to -1, 30 to 0)) {
            assertFails("invalidTimebase") { NativeCore.projectCreate("Test", num, den, 1920, 1080) }
        }
    }

    @Test
    fun aProjectCanChangeItsFrameRate() {
        val project = edited()
        val before = NativeCore.projectSerialize(project)
        val changed = project.apply("""{"type":"setTimebase","num":50,"den":1}""")
        assertTrue(changed, """"timebase":{"num":50,"den":1}""" in changed)
        assertTrue(changed, """"start":10,"length":10,"sourceIn":4""" in changed)
        assertTrue(changed, """"undoChangesRate":true,"redoChangesRate":false""" in changed)

        // The playhead moves like the cuts.
        assertEquals(10, NativeCore.frameFrom(25, 1, 50, 1, 5))
        assertEquals(3, NativeCore.frameFrom(50, 1, 25, 1, 5))
        assertEquals(9_600, NativeCore.sampleAt(project, 10))
        assertEquals("00:00:00:10", NativeCore.timecode(project, 10))
        assertFails("invalidTimebase") { NativeCore.frameFrom(12, 1, 50, 1, 5) }
        assertFails("invalidTimebase") { NativeCore.frameFrom(25, 1, 50, -1, 5) }
        assertFails("frameOutOfRange") { NativeCore.frameFrom(25, 1, 50, 1, Long.MAX_VALUE) }

        val undone = NativeCore.undo(project).decodeToString()
        assertTrue(undone, """"undoChangesRate":false,"redoChangesRate":true""" in undone)
        assertArrayEquals(before, NativeCore.projectSerialize(project))
    }

    @Test
    fun badInputBecomesATypedException() {
        assertFails("invalidCanvas") { NativeCore.projectCreate("Test", 25, 1, 17, 1080) }
        assertFails("invalidCanvas") { NativeCore.projectCreate("Test", 25, 1, -2, 1080) }
        assertFails("invalidJson") { NativeCore.projectOpen(ByteArray(0)) }
        assertFails("invalidJson") { NativeCore.projectOpen(byteArrayOf(-1, -2)) }
        assertFails("unsupportedSchema") { NativeCore.projectOpen("""{"schemaVersion":3}""".encodeToByteArray()) }

        val project = edited()
        val before = project.snapshot()
        assertFails("invalidTimebase") { project.apply("""{"type":"setTimebase","num":12,"den":1}""") }
        assertFails("splitOutsideClip") { project.apply("""{"type":"split","clip":3,"at":5}""") }
        assertFails("unknownClip") { project.apply("""{"type":"deleteClip","clip":9}""") }
        assertFails("invalidTimestamps") {
            NativeCore.assetAdd(project, meta.encodeToByteArray(), LongArray(0), NativeCore.NONE, 0)
        }
        assertFails("unknownTrack") { project.addAsset(track = 9) }
        assertFails("nothingToRedo") { NativeCore.redo(project) }
        assertFails("bufferTooSmall") { NativeCore.resolveVideo(project, 1, 0, LongArray(11)) }
        assertEquals("a refused call changed the project", before, project.snapshot())

        val overlap = assertThrows(SalepCoreException::class.java) {
            project.apply("""{"type":"insertClip","track":1,"asset":2,"start":9,"length":1,"sourceIn":0}""")
        }
        assertEquals("overlap" to "clip 3 is in the way", overlap.code to overlap.message)
    }

    @Test
    fun aClosedProjectCannotBeUsed() {
        val closed = NativeCore.projectCreate("Test", 25, 1, 1920, 1080)
        NativeCore.projectClose(closed)
        val next = create()
        assertNotEquals("a handle was used twice", closed, next)
        for (handle in listOf(closed, 0L, -1L, Long.MAX_VALUE)) {
            assertFails("unknownProject") { NativeCore.projectSerialize(handle) }
            assertFails("unknownProject") { NativeCore.snapshot(handle) }
            assertFails("unknownProject") { NativeCore.undo(handle) }
            assertFails("unknownProject") { NativeCore.resolveVideo(handle, 1, 0, LongArray(NativeCore.VIDEO_VALUES)) }
            assertFails("unknownProject") { NativeCore.projectClose(handle) }
        }
        next.snapshot()
    }

    @Test
    fun undoAndRedoReturnTheNewState() {
        val project = edited()
        val before = project.snapshot()
        assertTrue(""""canUndo":true,"canRedo":false""" in before)
        val file = NativeCore.projectSerialize(project)

        val split = project.apply("""{"type":"split","clip":3,"at":7}""")
        assertEquals(split, project.snapshot())
        assertTrue(""""id":4,"asset":2,"start":7,"length":3,"sourceIn":4""" in split)

        val undone = NativeCore.undo(project).decodeToString()
        assertEquals(undone, project.snapshot())
        assertTrue(""""canUndo":true,"canRedo":true""" in undone)
        // Everything is back except nextId, which never goes down.
        assertEquals(
            file.decodeToString().replace("\"nextId\": 4", "\"nextId\": 5"),
            NativeCore.projectSerialize(project).decodeToString(),
        )

        val redone = NativeCore.redo(project).decodeToString()
        assertTrue(""""id":4,"asset":2,"start":7""" in redone)
    }

    @Test
    fun anImportCanGoStraightOntoTheTrack() {
        val project = create()
        assertEquals(2, project.addAsset(track = 1))
        assertEquals(4, project.addAsset(track = 1))
        val state = project.snapshot()
        assertTrue(state, "\"length\":20,\"revision\":2" in state)
        assertTrue(state, "{\"id\":5,\"asset\":4,\"start\":10,\"length\":10,\"sourceIn\":0," in state)

        // In a gap, the clip starts at the given frame and stops at the next clip.
        project.apply("""{"type":"deleteClip","clip":3}""")
        assertEquals(6, project.addAsset(track = 1, frame = 4))
        assertTrue("{\"id\":7,\"asset\":6,\"start\":4,\"length\":6,\"sourceIn\":0," in project.snapshot())

        repeat(3) { NativeCore.undo(project) }
        val undone = NativeCore.undo(project).decodeToString()
        assertTrue(undone, "\"canUndo\":false" in undone)
    }

    @Test
    fun videoFramesAreResolved() {
        val project = edited()
        val out = LongArray(NativeCore.VIDEO_VALUES) { -7 }

        assertEquals(NativeCore.VIDEO_GAP, NativeCore.resolveVideo(project, 1, 4, out))
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 160_000), out)

        // Frame 7 is two frames into a clip that skips two. The sideways file fills the
        // upright canvas, measured in 1/256 pixels.
        val picture = longArrayOf(2, 4, 161_000, 0, 0, 1080 * 256, 1920 * 256, 90, 0, one, 0, 280_000)
        assertEquals(NativeCore.VIDEO_PICTURE, NativeCore.resolveVideo(project, 1, 7, out))
        assertArrayEquals(picture, out)

        // A project that was just opened has no timestamp tables.
        val reopened = open(NativeCore.projectSerialize(project))
        assertTrue(""""hasIndex":false""" in reopened.snapshot())
        assertEquals(NativeCore.VIDEO_MISSING, NativeCore.resolveVideo(reopened, 1, 7, out))
        assertArrayEquals(longArrayOf(2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 280_000), out)
        assertFails("indexMismatch") { NativeCore.assetAttachIndex(reopened, 2, longArrayOf(1_000)) }
        NativeCore.assetAttachIndex(reopened, 2, timestamps)
        assertFails("indexAlreadyAttached") { NativeCore.assetAttachIndex(reopened, 2, timestamps) }
        assertEquals(NativeCore.VIDEO_PICTURE, NativeCore.resolveVideo(reopened, 1, 7, out))
        assertArrayEquals(picture, out)

        assertFails("unknownTrack") { NativeCore.resolveVideo(project, 9, 0, out) }
        assertFails("frameOutOfRange") { NativeCore.resolveVideo(project, 1, -1, out) }
    }

    @Test
    fun audioIsResolvedAcrossACut() {
        val project = edited()
        val out = LongArray(2 * NativeCore.AUDIO_VALUES) { -7 }

        // The clip is 5 frames of 1,920 samples. Its source starts at
        // 9600 + samples(2 - 5) - 960 = 2880.
        assertEquals(1, NativeCore.resolveAudio(project, 1, 0, 20, out))
        assertArrayEquals(longArrayOf(2, 9600, 2880, 9600, -7, -7, -7, -7), out)

        project.apply("""{"type":"split","clip":3,"at":7}""")
        assertEquals(2, NativeCore.resolveAudio(project, 1, 0, 20, out))
        assertArrayEquals(longArrayOf(2, 9600, 2880, 3840, 2, 13_440, 6720, 5760), out)

        // Too small: it still says how many there are, and writes nothing.
        val small = LongArray(7) { -7 }
        assertEquals(2, NativeCore.resolveAudio(project, 1, 0, 20, small))
        assertArrayEquals(LongArray(7) { -7 }, small)

        assertEquals(0, NativeCore.resolveAudio(project, 1, 0, 5, out))
        assertFails("frameOutOfRange") { NativeCore.resolveAudio(project, 1, 5, 4, out) }
    }

    /** Ten frames of sound. */
    private val sound = """{"kind":"audio","uri":"content://3","name":"c.m4a","durationUs":400000,"audioOriginUs":0}"""
    private val image = """{"kind":"image","uri":"content://2","name":"b.png","width":540,"height":540}"""

    private fun Long.addToLayer(media: String, frame: Long): Long =
        NativeCore.assetAdd(this, media.encodeToByteArray(), LongArray(0), NativeCore.LAYER, frame)

    /** Asset 4, track 5 and clip 6 are an image, and track 7 and clip 8 a text. */
    private fun layered(): Long = edited().also {
        assertEquals(4, it.addToLayer(image, 4))
        it.apply(
            """{"type":"addText","start":0,"text":{"text":"Hi\n🎬","font":"sans","size":100000,""" +
                """"color":16777215,"align":"center"}}""",
        )
    }

    @Test
    fun layersAreResolvedOneByOne() {
        val project = layered()
        val out = LongArray(NativeCore.VIDEO_VALUES) { -7 }
        assertTrue(project.snapshot(), """"text":{"text":"Hi\n🎬","font":"sans",""" in project.snapshot())

        // The square image is as wide as the canvas.
        assertEquals(NativeCore.VIDEO_IMAGE, NativeCore.resolveVideo(project, 5, 4, out))
        assertArrayEquals(longArrayOf(4, 0, 0, 0, 420 * 256, 1080 * 256, 1080 * 256, 0, 0, one, 0, 160_000), out)
        assertEquals(NativeCore.VIDEO_GAP, NativeCore.resolveVideo(project, 5, 3, out))
        // The letters are a tenth of the canvas's width high.
        assertEquals(NativeCore.VIDEO_TEXT, NativeCore.resolveVideo(project, 7, 0, out))
        assertArrayEquals(longArrayOf(8, 108 * 256, 108 * 256, 0, 0, 1080 * 256, 1920 * 256, 0, 0, one, 0, 0), out)

        assertEquals(11, project.also { it.apply("""{"type":"addToLayer","asset":2,"start":6}""") }.addToLayer(sound, 0))
        val segments = LongArray(NativeCore.AUDIO_VALUES)
        assertEquals(1, NativeCore.resolveAudio(project, 12, 0, 20, segments))
        assertArrayEquals(longArrayOf(11, 0, 0, 19_200), segments)
        assertTrue(project.snapshot(), """"tracks":[{"id":12,"kind":"audio",""" in project.snapshot())

        // The second video, on track 9, covers everything from frame 6 on.
        assertEquals(1, NativeCore.lowestVisible(project, 5))
        assertEquals(9, NativeCore.lowestVisible(project, 6))
        assertFails("frameOutOfRange") { NativeCore.lowestVisible(project, -1) }
        assertFails("unknownProject") { NativeCore.lowestVisible(-1, 0) }
    }

    @Test
    fun mediaOnlyGoesOnItsOwnLayers() {
        val project = layered()
        val before = project.snapshot()
        assertFails("wrongLayer") {
            NativeCore.assetAdd(project, image.encodeToByteArray(), LongArray(0), 1, 20)
        }
        assertFails("invalidTimestamps") {
            NativeCore.assetAdd(project, image.encodeToByteArray(), timestamps, NativeCore.LAYER, 0)
        }
        assertFails("invalidJson") { project.addToLayer(image.replace("image", "other"), 0) }
        assertFails("invalidVolume") { project.apply("""{"type":"setVolume","track":1,"volume":201}""") }
        assertEquals(before, project.snapshot())
    }

    @Test
    fun picturesFollowTheFingers() {
        val project = layered()
        val before = project.snapshot()
        val out = LongArray(NativeCore.PICTURE_VALUES)
        val none = NativeCore.NONE
        NativeCore.movePicture(project, 6, 4, 54 * 256, 0, 500_000, 0, 0, out)
        val size = longArrayOf(540 * 256, 540 * 256)
        val moved = longArrayOf(50_000, 0, 500_000, 0, 324 * 256, 690 * 256) + size +
            longArrayOf(0, one, 0, none, none, 5_400, 0, 5_000, 0, 54_000, 54_000)
        assertArrayEquals(moved, out)
        // Near the middle it snaps, and says where. So does an angle of almost 90 degrees.
        NativeCore.movePicture(project, 6, 4, 54 * 256, 0, 500_000, 89_000, 60 * 256, out)
        val snapped = longArrayOf(0, 0, 500_000, 90_000, 270 * 256, 690 * 256) + size +
            longArrayOf(one, 0, 1, 540 * 256, 960 * 256, 0, 0, 5_000, 9_000, 54_000, 54_000)
        assertArrayEquals(snapped, out)

        assertFails("unknownClip") { NativeCore.movePicture(project, 99, 4, 0, 0, 1_000_000, 0, 0, out) }
        assertFails("frameOutOfRange") { NativeCore.movePicture(project, 6, -1, 0, 0, 1_000_000, 0, 0, out) }
        assertFails("invalidPlacement") { NativeCore.movePicture(project, 6, 4, 0, 0, 0, 0, 0, out) }
        assertFails("bufferTooSmall") { NativeCore.movePicture(project, 6, 4, 0, 0, 1, 0, 0, LongArray(18)) }
        assertEquals(before, project.snapshot())
    }

    @Test
    fun picturesAreAdjustedInHundredths() {
        val project = layered()
        val before = project.snapshot()
        val out = LongArray(NativeCore.PICTURE_VALUES)
        fun adjust(part: Int, how: Int, value: Long): List<Long> {
            NativeCore.adjustPicture(project, 6, 4, part, how, value, out)
            return out.take(4)
        }
        // A tenth of the canvas is 108 pixels across and 192 down.
        assertEquals(listOf<Long>(100_000, 0, 1_000_000, 0), adjust(NativeCore.PART_X, NativeCore.ADJUST_TO, 10_800))
        assertEquals(listOf<Long>(0, -100_000, 1_000_000, 0), adjust(NativeCore.PART_Y, NativeCore.ADJUST_BY, -19_200))
        assertEquals(listOf<Long>(0, 0, 1_001_000, 0), adjust(NativeCore.PART_SCALE, NativeCore.ADJUST_BY, 10))
        assertEquals(listOf<Long>(0, 0, 1_000_000, 30_000), adjust(NativeCore.PART_ANGLE, NativeCore.ADJUST_TO, 3_000))
        assertEquals("sine, cosine and the shown angle", listOf<Long>(536_870_912, 929_887_697, 3_000), listOf(out[8], out[9], out[16]))

        assertFails("invalidPart") { NativeCore.adjustPicture(project, 6, 4, 4, NativeCore.ADJUST_BY, 0, out) }
        assertFails("invalidAdjust") { NativeCore.adjustPicture(project, 6, 4, NativeCore.PART_X, 2, 0, out) }
        assertFails("bufferTooSmall") { NativeCore.adjustPicture(project, 6, 4, 0, 0, 0, LongArray(18)) }
        assertEquals(before, project.snapshot())
    }

    @Test
    fun keysAnimateAPicture() {
        val project = layered()
        val none = NativeCore.NONE
        val out = LongArray(NativeCore.KEY_VALUES) { -7 }
        fun info(property: Int, frame: Long): List<Long> {
            NativeCore.keyInfo(project, 6, property, frame, out)
            return out.toList()
        }
        assertEquals(listOf<Long>(0, 0, none, none, 0, 0, 0, 0, 0), info(NativeCore.PROPERTY_ANGLE, 10))

        // The image is on the frames from 4 on. It turns by 90 degrees up to frame 24.
        project.apply("""{"type":"addKey","clip":6,"frame":4,"property":"angle"}""")
        project.apply("""{"type":"addKey","clip":6,"frame":24,"property":"angle"}""")
        project.apply("""{"type":"setValues","clip":6,"frame":24,"values":{"angle":90000}}""")
        val line = NativeCore.CURVE_LINEAR.toLong()
        assertEquals(listOf(1, 1, none, 24, line, 0, 0, 0, 0), info(NativeCore.PROPERTY_ANGLE, 4))
        assertEquals(listOf(1, 0, 4, 24, line, 0, 0, 0, 0), info(NativeCore.PROPERTY_ANGLE, 14))
        assertEquals(listOf<Long>(1, 1, 4, none, 0, 0, 0, 0, 0), info(NativeCore.PROPERTY_ANGLE, 24))
        assertEquals(0L, info(NativeCore.PROPERTY_POSITION, 4)[0])
        assertEquals(0L, info(NativeCore.PROPERTY_SCALE, 4)[0])

        val shown = LongArray(NativeCore.VIDEO_VALUES)
        assertEquals(NativeCore.VIDEO_IMAGE, NativeCore.resolveVideo(project, 5, 14, shown))
        // 45 degrees, and soft edges.
        assertEquals(listOf<Long>(759_250_125, 759_250_125, 1), shown.slice(8..10))
        project.apply("""{"type":"setCurve","clip":6,"frame":14,"property":"angle","curve":"hold"}""")
        assertEquals(NativeCore.CURVE_HOLD.toLong(), info(NativeCore.PROPERTY_ANGLE, 14)[4])
        NativeCore.resolveVideo(project, 5, 14, shown)
        assertEquals(listOf(0, one, 1), shown.slice(8..10))
        project.apply("""{"type":"setCurve","clip":6,"frame":4,"property":"angle","curve":[420,0,580,1000]}""")
        assertEquals(listOf<Long>(NativeCore.CURVE_BEZIER.toLong(), 420, 0, 580, 1000), info(NativeCore.PROPERTY_ANGLE, 4).drop(4))

        val before = project.snapshot()
        assertTrue(before, """"keys":[{"clip":6,"frames":[4,24]}]""" in before)
        assertEquals(20, NativeCore.dragKey(project, 6, 24, 18, 20, 2))
        assertEquals(18, NativeCore.dragKey(project, 6, 24, 18, none, 2))
        assertEquals(5, NativeCore.dragKey(project, 6, 24, 1, none, 2))
        assertFails("unknownKey") { NativeCore.dragKey(project, 6, 23, 18, none, 2) }
        assertFails("invalidProperty") { info(3, 4) }
        assertFails("bufferTooSmall") { NativeCore.keyInfo(project, 6, 0, 4, LongArray(8)) }
        assertEquals(before, project.snapshot())

        project.apply("""{"type":"moveKeys","clip":6,"from":24,"to":5}""")
        assertFails("keyOverlap") { project.apply("""{"type":"moveKeys","clip":6,"from":5,"to":4}""") }
        assertFails("keyOutsideClip") { project.apply("""{"type":"addKey","clip":6,"frame":3,"property":"angle"}""") }
        assertFails("wrongLayer") {
            val clip = project.addToLayer(sound, 0) + 2
            project.apply("""{"type":"addKey","clip":$clip,"frame":3,"property":"angle"}""")
        }
        project.apply("""{"type":"clearKeys","clip":6,"frame":5,"property":"angle"}""")
        val file = NativeCore.projectSerialize(project)
        assertTrue(""""angle": 90000""" in file.decodeToString())
        assertArrayEquals(file, NativeCore.projectSerialize(open(file)))
    }

    @Test
    fun framesAndSamplesMatch() {
        val project = create()
        assertEquals(1920 * 7, NativeCore.sampleAt(project, 7))
        assertEquals(6, NativeCore.frameAtSample(project, 1920 * 7 - 1))
        assertEquals(7, NativeCore.frameAtSample(project, 1920 * 7))
        assertFails("frameOutOfRange") { NativeCore.sampleAt(project, -1) }
        assertFails("frameOutOfRange") { NativeCore.frameAtSample(project, -1) }
        assertFails("frameOutOfRange") { NativeCore.frameAtSample(project, Long.MAX_VALUE) }
    }

    @Test
    fun dragsSnap() {
        val project = edited()
        val none = NativeCore.NONE
        assertEquals(5, NativeCore.snap(project, 6, 0, none, 2, none))
        assertEquals(20, NativeCore.snap(project, 20, 0, none, 2, none))
        assertEquals(21, NativeCore.snap(project, 20, 0, 21, 2, none))
        // The end of a 3-frame clip lands on frame 5.
        assertEquals(2, NativeCore.snap(project, 3, 3, none, 2, none))
        // A clip does not snap to itself.
        assertEquals(6, NativeCore.snap(project, 6, 0, none, 2, 3))
        assertFails("frameOutOfRange") { NativeCore.snap(project, 6, 0, none, -1, none) }
    }

    @Test
    fun dragsLandWhereTheCommandWorks() {
        val project = edited()
        project.apply("""{"type":"insertClip","track":1,"asset":2,"start":12,"length":4,"sourceIn":0}""")
        val none = NativeCore.NONE
        val out = LongArray(NativeCore.SPAN_VALUES)

        // Clip 3 is on frames 5 to 9 and skips 2. The next clip starts at 12.
        fun drag(grip: Int, frame: Long, playhead: Long = none, threshold: Long = 0): List<Long> =
            listOf(NativeCore.drag(project, 3, grip, frame, playhead, threshold, out)) + out.toList()
        assertEquals(listOf<Long>(7, 7, 5, 2), drag(NativeCore.GRIP_CLIP, 9))
        assertEquals(listOf<Long>(3, 3, 7, 0), drag(NativeCore.GRIP_START, -4))
        assertEquals(listOf<Long>(12, 5, 7, 2), drag(NativeCore.GRIP_END, 11, threshold = 1))
        assertEquals(listOf<Long>(8, 5, 3, 2), drag(NativeCore.GRIP_END, 7, playhead = 8, threshold = 1))

        val before = project.snapshot()
        assertFails("unknownClip") { NativeCore.drag(project, 9, NativeCore.GRIP_CLIP, 0, none, 0, out) }
        assertFails("invalidGrip") { NativeCore.drag(project, 3, 3, 0, none, 0, out) }
        assertFails("bufferTooSmall") { NativeCore.drag(project, 3, 0, 0, none, 0, LongArray(2)) }
        assertEquals("a drag changed the project", before, project.snapshot())
        project.apply("""{"type":"trimEnd","clip":3,"to":8}""")
    }

    @Test
    fun newClipsGoInGapsOrAtTheEnd() {
        val project = edited()
        val out = LongArray(NativeCore.SPAN_VALUES)
        NativeCore.place(project, 1, 2, 1, out)
        assertArrayEquals(longArrayOf(1, 4, 0), out)
        NativeCore.place(project, 1, 2, 5, out)
        assertArrayEquals(longArrayOf(10, 10, 0), out)
        assertFails("unknownAsset") { NativeCore.place(project, 1, 9, 0, out) }
        assertFails("bufferTooSmall") { NativeCore.place(project, 1, 2, 0, LongArray(2)) }
    }

    @Test
    fun thumbnailsAreFound() {
        val project = edited()
        val out = LongArray(3 * NativeCore.THUMBNAIL_VALUES) { -7 }

        // The clip starts at source frame 2, in the middle of the first group of four.
        assertEquals(2, NativeCore.filmstrip(project, 2, 5, 5, 2, 0, 50, 3, out))
        assertArrayEquals(longArrayOf(5, 7, 2, 81_000, 7, 10, 4, 161_000, -7, -7, -7, -7), out)

        // Too small: it still says how many there are, and writes nothing.
        val small = LongArray(7) { -7 }
        assertEquals(5, NativeCore.filmstrip(project, 2, 5, 5, 2, 0, 50, 1, small))
        assertArrayEquals(LongArray(7) { -7 }, small)

        assertFails("unknownAsset") { NativeCore.filmstrip(project, 9, 5, 5, 2, 0, 50, 3, out) }
        assertFails("frameOutOfRange") { NativeCore.filmstrip(project, 2, 5, 5, 2, 0, 50, 0, out) }
    }

    @Test
    fun rulerMarksAreRound() {
        val project = create()
        assertEquals(5, NativeCore.rulerStep(project, 2))
        assertEquals(125, NativeCore.rulerStep(project, 60))
        assertFails("frameOutOfRange") { NativeCore.rulerStep(project, 0) }
    }

    @Test
    fun timecodeCountsFrames() {
        assertEquals("01:00:01:24", NativeCore.timecode(create(), 3601 * 25 + 24))
        assertFails("frameOutOfRange") { NativeCore.timecode(create(), -1) }
    }

    /** Playback reads frames while the screen edits. */
    @Test
    fun threadsCanShareAProject() {
        val project = edited()
        val threads = Executors.newFixedThreadPool(4)
        try {
            val readers = List(3) {
                Callable {
                    val out = LongArray(NativeCore.VIDEO_VALUES)
                    repeat(2_000) {
                        val status = NativeCore.resolveVideo(project, 1, 7, out)
                        // The clip is at frame 5 or at frame 6, never anything between.
                        check(status == NativeCore.VIDEO_PICTURE && out[1] in 3..4) { out.toList() }
                        check(NativeCore.resolveAudio(project, 1, 0, 20, out) == 1)
                    }
                }
            }
            val writer = Callable {
                repeat(500) {
                    project.apply("""{"type":"moveClip","clip":3,"start":6}""")
                    NativeCore.undo(project)
                }
            }
            threads.invokeAll(readers + writer).forEach { it.get() }
        } finally {
            threads.shutdownNow()
        }
        assertTrue(""""revision":1002""" in project.snapshot())
    }
}
