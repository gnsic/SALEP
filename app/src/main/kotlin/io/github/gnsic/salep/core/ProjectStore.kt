// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.core

import android.util.AtomicFile
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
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
            SavedProject(number, project, file(number)).also { it.save() }
        }
    }

    fun open(number: Int): SavedProject {
        val file = file(number)
        val project = Project.open(file.readFully())
        return closeOnFailure(project) { SavedProject(number, project, file) }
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
 */
class SavedProject internal constructor(
    val number: Int,
    private val project: Project,
    private val file: AtomicFile,
) : Closeable {
    var state: ProjectState = project.state()
        private set

    var isSaved = true
        private set

    fun apply(command: JSONObject) = edit { project.apply(command) }

    fun undo() = edit { project.undo() }

    fun redo() = edit { project.redo() }

    fun save() {
        isSaved = false
        val json = project.serialize()
        val stream = file.startWrite()
        try {
            stream.write(json)
            // AtomicFile does this too, but only logs a failure.
            stream.fd.sync()
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
        file.finishWrite(stream)
        isSaved = true
    }

    override fun close() = project.close()

    private inline fun edit(change: () -> ProjectState) {
        val before = state.revision
        state = change()
        if (state.revision != before || !isSaved) save()
    }
}
