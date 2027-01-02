// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import android.util.AtomicFile
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** A project in the list. It has either a [state], or a [problem] that stops it from opening. */
data class ProjectEntry(
    val number: Int,
    val modified: Long,
    val state: ProjectState?,
    val duration: String,
    val problem: String?,
)

/**
 * The project folders, `<root>/<number>/project.json`.
 *
 * Everything here reads or writes files, so never call it on the main thread. Use one
 * thread at a time.
 */
class ProjectStore(private val root: File) {
    /** All projects, the last changed first. Also clears up after an interrupted create or delete. */
    fun list(): List<ProjectEntry> {
        root.listFiles { file -> file.name.endsWith(DELETED) }?.forEach { it.deleteRecursively() }
        return numbers().mapNotNull(::entry).sortedWith(compareBy({ -it.modified }, { -it.number }))
    }

    /** A number that no project uses. */
    fun nextNumber(): Int = (numbers().maxOrNull() ?: 0) + 1

    fun create(name: String, timebase: Timebase, canvas: Canvas): SavedProject {
        // Rust checks the values before anything is written.
        val project = Project.create(name, timebase, canvas)
        return closeOnFailure(project) {
            val number = nextNumber()
            if (!folder(number).mkdirs()) throw IOException("Cannot create ${folder(number)}")
            SavedProject(number, project, file(number), indexes(number)).also { it.save() }
        }
    }

    fun open(number: Int): SavedProject {
        val file = file(number)
        val project = Project.open(file.readFully())
        return closeOnFailure(project) {
            SavedProject(number, project, file, indexes(number)).also { it.readIndexes() }
        }
    }

    fun rename(number: Int, name: String) = open(number).use { it.apply(Command.rename(name)) }

    fun delete(number: Int) {
        // Renaming happens all at once, so a project is never left half deleted.
        val doomed = File(root, "$number$DELETED")
        if (!folder(number).renameTo(doomed)) throw IOException("Cannot delete ${folder(number)}")
        doomed.deleteRecursively()
    }

    private fun entry(number: Int): ProjectEntry? {
        val entry = try {
            Project.open(file(number).readFully()).use { project ->
                val state = project.state()
                ProjectEntry(number, 0, state, project.timecode(state.length), null)
            }
        } catch (_: FileNotFoundException) {
            // There is no project. This only removes the folder if it is empty.
            folder(number).delete()
            return null
        } catch (error: SalepCoreException) {
            ProjectEntry(number, 0, null, "", error.code)
        } catch (_: IOException) {
            ProjectEntry(number, 0, null, "", UNREADABLE)
        }
        // Reading comes first, because it puts the old file back after an interrupted save.
        return entry.copy(modified = json(number).lastModified())
    }

    private fun numbers(): List<Int> = root.list().orEmpty().mapNotNull(String::toIntOrNull)

    private fun folder(number: Int) = File(root, number.toString())

    private fun json(number: Int) = File(folder(number), "project.json")

    private fun file(number: Int) = AtomicFile(json(number))

    private fun indexes(number: Int) = File(folder(number), "index")

    private inline fun <T> closeOnFailure(project: Project, body: () -> T): T =
        try {
            body()
        } catch (error: Exception) {
            project.close()
            throw error
        }

    companion object {
        /** The [ProjectEntry.problem] of a file that Android cannot read. */
        const val UNREADABLE = "unreadable"

        private const val DELETED = ".deleted"
    }
}

/**
 * An open project that writes itself to disk after every edit.
 *
 * When an edit returns, it is already saved. If saving fails, the edit throws [IOException],
 * but it has still happened: [state] is up to date and [save] can be tried again.
 *
 * Edits need one thread at a time. What only asks Rust something can be used from any thread:
 * [index], [resolveVideo], [resolveAudio], [lowestVisible], [sampleAt], [frameAtSample], [timecode],
 * [snap], [drag], [movePicture], [adjustPicture], [keyInfo], [dragKey], [filmstrip] and [rulerStep].
 */
class SavedProject internal constructor(
    val number: Int,
    private val project: Project,
    private val file: AtomicFile,
    private val indexFolder: File,
) : Closeable {
    private val indexes = ConcurrentHashMap<Long, FrameIndex>()
    private val unsavedIndexes = mutableSetOf<Long>()

    var state: ProjectState = project.state()
        private set

    var isSaved = true
        private set

    fun apply(command: JSONObject) = edit { project.apply(command) }

    fun undo() = edit { project.undo() }

    fun redo() = edit { project.redo() }

    /** Adds media and a clip of it where [insert] would put one, as one edit. */
    fun import(media: JSONObject, index: FrameIndex, frame: Long) = edit {
        val asset = project.import(media, index, state.track, frame)
        indexes[asset] = index
        unsavedIndexes += asset
        project.state()
    }

    /**
     * Adds media and a clip of it that starts at [frame] on the highest layer that is free there, or on
     * a new one, as one edit. Only a video has an [index].
     */
    fun importToLayer(media: JSONObject, index: FrameIndex?, frame: Long) = edit {
        val asset = project.import(media, index, NativeCore.LAYER, frame)
        if (index != null) {
            indexes[asset] = index
            unsavedIndexes += asset
        }
        project.state()
    }

    /** Adds another clip of [asset]: in the gap at [frame], or at the end if there is none. */
    fun insert(asset: Long, frame: Long) = edit { project.insert(state.track, asset, frame) }

    /** Gives an asset the index it has lost. This is not an edit. */
    fun restoreIndex(asset: Long, index: FrameIndex) {
        project.attachIndex(asset, index)
        indexes[asset] = index
        unsavedIndexes += asset
        state = project.state()
        saveIndexes()
    }

    /** The index of an asset, or null if it is lost. */
    fun index(asset: Long): FrameIndex? = indexes[asset]

    /** Fills [out] and returns one of the `VIDEO_` values of [NativeCore]. */
    fun resolveVideo(track: Long, frame: Long, out: LongArray): Int = project.resolveVideo(track, frame, out)

    /** Fills [out] with the sound between two frames, and returns the number of segments. */
    fun resolveAudio(track: Long, start: Long, end: Long, out: LongArray): Int =
        project.resolveAudio(track, start, end, out)

    /** The ID of the lowest track that has to be drawn at [frame]. */
    fun lowestVisible(frame: Long): Long = project.lowestVisible(frame)

    /** The first audio sample of [frame]. */
    fun sampleAt(frame: Long): Long = project.sampleAt(frame)

    /** The frame to show while [sample] is heard. */
    fun frameAtSample(sample: Long): Long = project.frameAtSample(sample)

    fun timecode(frame: Long): String = project.timecode(frame)

    fun snap(frame: Long, threshold: Long): Long = project.snap(frame, threshold)

    fun drag(clip: Clip, grip: Grip, frame: Long, playhead: Long, threshold: Long): Landing =
        project.drag(clip, grip, frame, playhead, threshold)

    fun movePicture(clip: Clip, frame: Long, gesture: Gesture, threshold: Long): PictureMove =
        project.movePicture(clip, frame, gesture, threshold)

    fun adjustPicture(clip: Clip, frame: Long, part: Part, value: Long, isStep: Boolean): PictureMove =
        project.adjustPicture(clip, frame, part, value, isStep)

    fun keyInfo(clip: Long, property: Property, frame: Long): KeyInfo = project.keyInfo(clip, property, frame)

    fun dragKey(clip: Long, from: Long, to: Long, playhead: Long, threshold: Long): Long =
        project.dragKey(clip, from, to, playhead, threshold)

    fun filmstrip(clip: Clip, from: Long, to: Long, atLeast: Long): List<Thumbnail> =
        project.filmstrip(clip, from, to, atLeast)

    fun rulerStep(atLeast: Long): Long = project.rulerStep(atLeast)

    fun save() {
        isSaved = false
        // First, so that a saved project never mentions an index that is not there.
        saveIndexes()
        file.replace(project.serialize())
        isSaved = true
    }

    /** Reads what [save] wrote. An index that is damaged can be made again from the video. */
    internal fun readIndexes() {
        // These are from imports that were undone, or never saved.
        val known = state.assets.map { indexFile(it.id).name }
        indexFolder.listFiles { file -> file.name !in known }?.forEach { it.delete() }
        for (asset in state.assets) {
            if (asset.kind != TrackKind.VIDEO) continue
            try {
                val index = AtomicFile(indexFile(asset.id)).openRead().use(FrameIndex::read)
                project.attachIndex(asset.id, index)
                indexes[asset.id] = index
            } catch (_: IOException) {
                continue
            } catch (_: SalepCoreException) {
                continue
            }
        }
        state = project.state()
    }

    private fun saveIndexes() {
        for (asset in unsavedIndexes.toList()) {
            if (!indexFolder.isDirectory && !indexFolder.mkdirs()) throw IOException("Cannot create $indexFolder")
            AtomicFile(indexFile(asset)).replace(indexes.getValue(asset).toBytes())
            unsavedIndexes -= asset
        }
    }

    private fun indexFile(asset: Long) = File(indexFolder, "$asset.pts")

    override fun close() = project.close()

    private inline fun edit(change: () -> ProjectState) {
        val before = state.revision
        state = change()
        if (state.revision != before || !isSaved) save()
    }
}

/** Writes all of [bytes], or keeps the old file. */
private fun AtomicFile.replace(bytes: ByteArray) {
    val stream = startWrite()
    try {
        stream.write(bytes)
        // AtomicFile does this too, but only logs a failure.
        stream.fd.sync()
    } catch (error: IOException) {
        failWrite(stream)
        throw error
    }
    finishWrite(stream)
}
