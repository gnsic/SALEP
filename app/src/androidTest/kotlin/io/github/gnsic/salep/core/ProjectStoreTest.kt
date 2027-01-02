// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import android.util.AtomicFile
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Saves real files with the real Rust library. A new store stands for a restarted app. */
class ProjectStoreTest {
    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "store-test")
    private val hd = Canvas(1920, 1080)
    private val square = Canvas(1080, 1080)

    @Before
    @After
    fun clean() {
        root.deleteRecursively()
    }

    private fun store() = ProjectStore(root)

    private fun create(name: String = "Trip") = store().create(name, Timebase.FPS_29_97, hd)

    private fun reopened(number: Int): ProjectState = store().open(number).use { it.state }

    @Test
    fun everyEditIsOnDiskWhenTheCallReturns() {
        val project = create()
        assertEquals("Trip" to hd, reopened(project.number).let { it.name to it.canvas })

        project.apply(Command.setCanvas(square))
        assertEquals(square, reopened(project.number).canvas)
        project.undo()
        assertEquals(hd, reopened(project.number).canvas)
        project.redo()
        assertEquals(square, reopened(project.number).canvas)
        assertTrue(project.isSaved)

        // A refused edit changes neither the project nor the file.
        assertThrows(SalepCoreException::class.java) { project.apply(Command.setCanvas(Canvas(17, 16))) }
        assertEquals(square, project.state.canvas)
        assertEquals(square, reopened(project.number).canvas)
        project.close()
    }

    @Test
    fun aSaveThatStopsHalfwayKeepsTheOldVersion() {
        val project = create()
        project.apply(Command.setCanvas(square))
        project.close()

        // Do what a save does, but stop in the middle, as if the app was killed.
        val file = File(root, "${project.number}/project.json")
        val unfinished = AtomicFile(file).startWrite()
        unfinished.write("""{"schemaVersion":1,"na""".encodeToByteArray())
        unfinished.close()

        assertEquals(square, store().list().single().state?.canvas)
        assertEquals(square, reopened(project.number).canvas)
        store().open(project.number).use { it.apply(Command.setCanvas(hd)) }
        assertEquals(hd, reopened(project.number).canvas)
    }

    @Test
    fun aFailedSaveIsReportedAndCanBeRepeated() {
        val project = create()
        val folder = File(root, project.number.toString())
        val away = File(root, "away")
        assertTrue(folder.renameTo(away))
        folder.writeText("in the way")

        assertThrows(IOException::class.java) { project.apply(Command.setCanvas(square)) }
        assertEquals("the edit itself still happened", square, project.state.canvas)
        assertFalse(project.isSaved)

        assertTrue(folder.delete() && away.renameTo(folder))
        project.save()
        assertTrue(project.isSaved)
        assertEquals(square, reopened(project.number).canvas)
        project.close()
    }

    private val index = FrameIndex(LongArray(60) { it * 1_000_000L / 30 }, longArrayOf(0, 1_000_000))

    private fun media(name: String) = JSONObject()
        .put("uri", "content://test/$name").put("name", name).put("durationUs", 2_000_000)
        .put("audioOriginUs", JSONObject.NULL).put("width", 320).put("height", 180).put("rotation", 0)

    private fun indexFiles(number: Int) = File(root, "$number/index").list().orEmpty().sorted()

    @Test
    fun anImportIsOneEditAndIsSavedWithItsIndex() {
        val project = create()
        project.import(media("a.mp4"), index, 0)
        project.import(media("b.mp4"), index, 0)
        val (first, second) = project.state.assets.map { it.id }
        assertEquals(listOf("$first.pts", "$second.pts"), indexFiles(project.number))
        assertEquals(2, reopened(project.number).assets.count { it.hasIndex })

        // The clips follow each other, and undo takes a clip and its video away together.
        assertEquals(project.state.clips[0].end, project.state.clips[1].start)
        project.undo()
        assertEquals(listOf(first), project.state.assets.map { it.id })
        assertEquals(1, project.state.clips.size)
        project.redo()
        assertEquals(2, project.state.clips.size)
        project.undo()
        project.close()

        // Nothing can bring the second one back after a restart, so its index goes too.
        reopened(project.number)
        assertEquals(listOf("$first.pts"), indexFiles(project.number))
    }

    private val image = JSONObject()
        .put("kind", "image").put("uri", "content://test/logo.png").put("name", "logo.png").put("width", 64).put("height", 32)
    private val sound = JSONObject()
        .put("kind", "audio").put("uri", "content://test/song.m4a").put("name", "song.m4a")
        .put("durationUs", 4_000_000).put("audioOriginUs", -21_333)

    /** From the lowest to the highest: sound, video, image, text. */
    private fun layered(): SavedProject = create().also {
        it.import(media("a.mp4"), index, 0)
        it.importToLayer(image, null, 10)
        it.importToLayer(sound, null, 20)
        it.apply(Command.addText(Text("Two\nlines 🎬", Font.SERIF, 80_000, 0xFF8000, Align.RIGHT), 30))
    }

    @Test
    fun layersAreOnDiskToo() {
        val project = layered()
        val (song, main, logo, words) = project.state.tracks
        assertEquals(
            listOf(TrackKind.AUDIO, TrackKind.VIDEO, TrackKind.IMAGE, TrackKind.TEXT),
            project.state.tracks.map { it.kind },
        )
        assertEquals("the main layer is the lowest one with video", main.id to main.clips, project.state.track to project.state.clips)
        assertEquals(listOf(20L, 0L, 10L, 30L), project.state.tracks.map { it.clips.single().start })
        val text = words.clips.single().text
        assertEquals(Text("Two\nlines 🎬", Font.SERIF, 80_000, 0xFF8000, Align.RIGHT), text)
        // Only videos have an index, and nothing is missing without one.
        assertEquals(listOf("${main.clips.single().asset}.pts"), indexFiles(project.number))

        project.apply(Command.setVolume(song.id, 40))
        project.apply(Command.setText(words.clips.single().id, text!!.copy(text = "Other", font = Font.CURSIVE)))
        project.apply(Command.moveTrack(logo.id, up = true))
        val placement = Placement(fills = false, offsetX = -10_000, offsetY = 20_000, scale = 500_000)
        project.apply(Command.setPlacement(logo.clips.single().id, placement))
        val state = project.state
        assertEquals(listOf(song.id, main.id, words.id, logo.id), state.tracks.map { it.id })
        assertEquals(40, state.tracks[0].volume)
        assertEquals("Other" to Font.CURSIVE, state.clip(words.clips.single().id)?.text?.let { it.text to it.font })
        assertEquals(placement, state.clip(logo.clips.single().id)?.placement)
        assertEquals(TrackKind.IMAGE, state.trackOf(logo.clips.single().id)?.kind)
        project.close()

        val opened = reopened(project.number)
        assertEquals(state.tracks, opened.tracks)
        assertTrue(opened.assets.all { it.hasIndex })
    }

    @Test
    fun aLayerThatWasJustRemovedIsEmpty() {
        layered().use { project ->
            val before = project.state
            val (song, _, logo) = before.tracks
            project.apply(Command.deleteTrack(logo.id))
            project.apply(Command.deleteTrack(song.id))
            // Playback still asks about them until it gets the new state.
            val out = LongArray(NativeCore.VIDEO_VALUES)
            assertEquals(NativeCore.VIDEO_GAP, project.resolveVideo(logo.id, 20, out))
            assertEquals(0, project.resolveAudio(song.id, 20, 21, out))
        }
    }

    @Test
    fun anEmptyProjectCanChangeItsRateBeforeItsFirstVideo() {
        val project = create()
        project.apply(Command.setTimebase(Timebase.FPS_60))
        project.close()
        assertEquals(Timebase.FPS_60 to 0, reopened(project.number).let { it.timebase to it.clips.size })

        store().open(project.number).use { it.import(media("a.mp4"), index, 0) }
        // Two seconds.
        assertEquals(120, reopened(project.number).length)
        store().open(project.number).use {
            it.apply(Command.setTimebase(Timebase.FPS_25))
            assertTrue(it.state.undoChangesRate)
        }
        assertEquals(Timebase.FPS_25 to 50L, reopened(project.number).let { it.timebase to it.length })
    }

    @Test
    fun anIndexThatCannotBeSavedIsSavedLater() {
        val project = create()
        val inTheWay = File(root, "${project.number}/index")
        inTheWay.writeText("not a folder")
        assertThrows(IOException::class.java) { project.import(media("a.mp4"), index, 0) }
        assertFalse(project.isSaved)
        assertEquals("the file never mentions a missing index", 0, reopened(project.number).assets.size)

        inTheWay.delete()
        project.save()
        assertTrue(project.isSaved)
        assertTrue(reopened(project.number).assets.single().hasIndex)
        project.close()
    }

    @Test
    fun theListShowsEveryProject() {
        assertEquals(emptyList<ProjectEntry>(), store().list())
        create("One").close()
        create("Two").close()
        File(root, "1/project.json").setLastModified(1_000_000_000_000)
        File(root, "2/project.json").setLastModified(1_000_000_060_000)
        assertEquals(listOf("Two", "One"), store().list().map { it.state?.name })
        assertEquals(3, store().nextNumber())

        store().rename(1, "First")
        assertEquals("First", reopened(1).name)
        assertThrows(SalepCoreException::class.java) { store().rename(1, " ") }
        assertEquals("First", reopened(1).name)
    }

    @Test
    fun damagedAndNewerProjectsAreListedAndLeftAlone() {
        val contents = mapOf("damaged" to "{", "newer" to """{"schemaVersion":3}""")
        contents.values.forEach { text ->
            val number = create().also { it.close() }.number
            File(root, "$number/project.json").writeText(text)
        }
        val entries = store().list().sortedBy { it.number }
        assertEquals(listOf(null, null), entries.map { it.state })
        assertEquals(listOf("invalidJson", "unsupportedSchema"), entries.map { it.problem })
        assertThrows(SalepCoreException::class.java) { store().open(2) }
        assertEquals(contents.getValue("newer"), File(root, "2/project.json").readText())
    }

    @Test
    fun deletingRemovesOnlyThatProject() {
        create("One").close()
        create("Two").close()
        File(root, "1/index").mkdir()
        File(root, "1/index/2.pts").writeText("data")
        store().delete(1)
        assertFalse(File(root, "1").exists())
        assertEquals(listOf("Two"), store().list().map { it.state?.name })
    }

    @Test
    fun whatAnInterruptedCreateOrDeleteLeavesIsRemoved() {
        create("Keep").close()
        assertTrue(File(root, "7").mkdir())
        File(root, "8.deleted/index").mkdirs()
        File(root, "8.deleted/project.json").writeText("{}")
        // A folder that still holds something is never removed.
        File(root, "9/index").mkdirs()

        assertEquals(listOf(1), store().list().map { it.number })
        assertEquals(listOf("1", "9"), root.list()?.sorted())
        assertEquals(10, store().nextNumber())
    }

    @Test
    fun aRefusedProjectLeavesNothingBehind() {
        assertThrows(SalepCoreException::class.java) { create(" ") }
        assertNull(root.list()?.firstOrNull())
    }

    /** Every drag ends with this, so it has to be quick. */
    @Test
    fun savingALongProjectIsMeasured() {
        create().use { project ->
            project.import(media("a.mp4"), index, 0)
            val clip = project.state.clips.single()
            repeat(300) { project.insert(clip.asset, project.state.length) }
            val times = (1..20).map {
                val last = project.state.clips.last()
                val started = System.nanoTime()
                project.apply(Command.drop(last.id, Grip.CLIP, last.start + 1))
                (System.nanoTime() - started) / 1_000_000
            }.sorted()
            Log.i("SalepTest", "one edit of ${project.state.clips.size} clips, with saving: ${times[10]} ms, at most ${times.last()} ms")
            assertEquals(project.state.clips, reopened(project.number).clips)
        }
    }
}
