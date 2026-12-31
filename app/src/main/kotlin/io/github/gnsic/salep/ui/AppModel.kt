// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.Project
import io.github.gnsic.salep.core.ProjectEntry
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.media.Preview
import io.github.gnsic.salep.media.Shown
import io.github.gnsic.salep.media.VideoDecoder
import io.github.gnsic.salep.media.VideoEncoders
import io.github.gnsic.salep.media.VideoException
import io.github.gnsic.salep.media.VideoFile
import io.github.gnsic.salep.media.VideoInfo
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    /** [entries] is null until the list has been read. */
    data class Projects(val entries: List<ProjectEntry>?) : Screen

    data class NewProject(val number: Int, val presets: List<CanvasPreset>) : Screen

    /** [isSaved] is false when the last edit could not be written to disk. */
    data class Editor(
        val project: ProjectState,
        val isSaved: Boolean,
        val presets: List<CanvasPreset>,
    ) : Screen
}

/**
 * What is on screen, and everything a screen can ask for.
 *
 * All file and Rust work runs on one background thread, in the order it was asked for.
 * A screen shows an edit only after it was saved.
 */
class AppModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val store = ProjectStore(File(app.filesDir, "projects"))
    private val disk = Dispatchers.IO.limitedParallelism(1)

    // Never cancelled, so an edit that was asked for just before the app closes still happens.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var project: SavedProject? = null
    private var preview: Preview? = null
    private var importJob: Job? = null

    // Reading the codec list is slow, so this is only used on the background thread.
    private val presets by lazy { canvasPresets(VideoEncoders::canEncode) }

    val coreVersion: String = NativeCore.coreVersion()

    var screen: Screen by mutableStateOf(Screen.Projects(null))
        private set

    /** Why the last request failed: a code from Rust, or one of the constants below. */
    var problem: String? by mutableStateOf(null)
        private set

    /** True while projects are created, opened, renamed or deleted. */
    var isBusy by mutableStateOf(false)
        private set

    /** The frame in the preview, and its time in words. */
    var frame by mutableLongStateOf(0)
        private set
    var timecode by mutableStateOf("")
        private set

    /** What the preview found at [frame]. */
    var shown by mutableStateOf(Shown.GAP)
        private set

    /** From 0 to 1 while a video is being read, and null otherwise. */
    var importProgress: Float? by mutableStateOf(null)
        private set

    /** True after importing an HDR video that this phone cannot convert. */
    var hasWrongColors by mutableStateOf(false)
        private set

    init {
        exclusive {
            // After Android stopped the app in the background, go back to the same project.
            val number = savedState.get<Int>(OPEN_PROJECT)
            if (number == null) showProjects() else openNow(number)
        }
    }

    fun clearProblem() {
        problem = null
    }

    fun newProject() = exclusive {
        screen = withContext(disk) { Screen.NewProject(store.nextNumber(), presets) }
    }

    fun showList() = exclusive { showProjects() }

    fun create(name: String, timebase: Timebase, canvas: Canvas) = exclusive {
        show(
            withContext(disk) {
                checkCanvas(canvas)
                store.create(name, timebase, canvas)
            },
        )
    }

    fun open(number: Int) = exclusive { openNow(number) }

    fun rename(number: Int, name: String, onDone: () -> Unit) = exclusive {
        withContext(disk) { store.rename(number, name) }
        showProjects()
        onDone()
    }

    fun delete(number: Int) = exclusive {
        withContext(disk) { store.delete(number) }
        showProjects()
    }

    fun undo() = edit { if (it.state.canUndo) it.undo() }

    fun redo() = edit { if (it.state.canRedo) it.redo() }

    fun retrySave() = edit { it.save() }

    fun setCanvas(canvas: Canvas, onDone: () -> Unit) = edit(onDone) {
        checkCanvas(canvas)
        it.apply(Command.setCanvas(canvas))
    }

    fun setFills(clip: Long, fills: Boolean) = edit { it.apply(Command.setPlacement(clip, fills)) }

    /** Shows another frame. Values outside the project go to its first or last frame. */
    fun seek(to: Long) {
        val editing = project ?: return
        val state = (screen as? Screen.Editor)?.project ?: return
        frame = to.coerceIn(0, maxOf(state.length - 1, 0))
        timecode = editing.timecode(frame)
        preview?.show(editing, state, frame)
    }

    fun attachPreview(surface: Surface, width: Int, height: Int) {
        preview?.attach(surface, width, height)
    }

    fun detachPreview() {
        preview?.detach()
    }

    /** Adds a video at the end. It stays where it is; the project only remembers its address. */
    fun import(uri: Uri) {
        if (importJob?.isActive == true) return
        importProgress = 0f
        importJob = attempt {
            try {
                keepAccess(uri)
                val (info, showsRightColors) = withContext(Dispatchers.IO) {
                    VideoFile.open(getApplication(), uri).use { file ->
                        val colors = VideoDecoder.showsRightColors(file)
                        val info = file.read { progress ->
                            ensureActive()
                            scope.launch { if (importProgress != null) importProgress = progress }
                        }
                        info to colors
                    }
                }
                editNow { it.import(info.toJson(), info.index) }
                hasWrongColors = !showsRightColors
            } finally {
                importProgress = null
            }
        }
    }

    fun cancelImport() {
        importJob?.cancel()
    }

    fun acceptColors() {
        hasWrongColors = false
    }

    /** Without this, Android forgets the permission when the app closes. */
    private fun keepAccess(uri: Uri) {
        try {
            getApplication<Application>().contentResolver
                .takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (error: SecurityException) {
            throw VideoException(NOT_KEPT, "No lasting access to $uri", error)
        }
    }

    /** Closes the project. If it still cannot be saved, asks first by setting [problem]. */
    fun leaveEditor(evenIfUnsaved: Boolean = false) = exclusive {
        val leaving = project ?: return@exclusive
        val canLeave = withContext(disk) {
            try {
                if (!leaving.isSaved) leaving.save()
            } catch (_: IOException) {
                if (!evenIfUnsaved) return@withContext false
            }
            true
        }
        if (!canLeave) {
            problem = UNSAVED
            return@exclusive
        }
        closePreview()
        project = null
        withContext(disk) { leaving.close() }
        savedState.remove<Int>(OPEN_PROJECT)
        showProjects()
    }

    override fun onCleared() {
        importJob?.cancel()
        closePreview()
        val leaving = project ?: return
        project = null
        // Runs after every edit that is still waiting.
        CoroutineScope(disk).launch { leaving.close() }
    }

    private suspend fun showProjects() {
        val entries = withContext(disk) { store.list() }
        screen = Screen.Projects(entries)
    }

    private suspend fun openNow(number: Int) {
        try {
            show(withContext(disk) { store.open(number) })
        } catch (error: Exception) {
            savedState.remove<Int>(OPEN_PROJECT)
            showProjects()
            throw error
        }
    }

    private suspend fun show(opened: SavedProject) {
        project = opened
        savedState[OPEN_PROJECT] = opened.number
        preview = Preview(getApplication()) { found -> scope.launch(Dispatchers.Main) { shown = found } }
        frame = 0
        showEditor(withContext(disk) { editorFor(opened) })
        restoreIndexes(opened)
    }

    private fun showEditor(editor: Screen.Editor) {
        screen = editor
        // An edit can change the picture, or how long the project is.
        seek(frame)
    }

    private fun closePreview() {
        preview?.close()
        preview = null
    }

    /** Reads videos again whose index is lost or damaged. Until then the preview says so. */
    private fun restoreIndexes(opened: SavedProject) {
        val lost = opened.state.assets.filter { !it.hasIndex }
        if (lost.isEmpty()) return
        scope.launch {
            for (asset in lost) {
                try {
                    val info: VideoInfo = withContext(Dispatchers.IO) {
                        VideoFile.open(getApplication(), asset.uri.toUri()).use { it.read { ensureActive() } }
                    }
                    if (project !== opened) return@launch
                    showEditor(
                        withContext(disk) {
                            opened.restoreIndex(asset.id, info.index)
                            editorFor(opened)
                        },
                    )
                } catch (_: IOException) {
                    // The video is gone. The preview says so at its clips.
                } catch (_: SalepCoreException) {
                    // The video has changed since it was imported, or the project was closed.
                }
            }
        }
    }

    private fun editorFor(project: SavedProject) = Screen.Editor(project.state, project.isSaved, presets)

    /** Runs on the background thread. Rust explains bad sizes first; then the encoder decides. */
    private fun checkCanvas(canvas: Canvas) {
        Project.create("Check", Timebase.FPS_24, canvas).close()
        if (!VideoEncoders.canEncode(canvas)) throw CannotEncode()
    }

    private fun edit(onDone: () -> Unit = {}, change: (SavedProject) -> Unit) {
        attempt {
            editNow(change)
            onDone()
        }
    }

    private suspend fun editNow(change: (SavedProject) -> Unit) {
        val editing = project ?: return
        val editor = withContext(disk) {
            try {
                change(editing)
            } catch (_: IOException) {
                // The edit happened but is not on disk. The editor shows that.
            }
            editorFor(editing)
        }
        if (project === editing) showEditor(editor)
    }

    /** For work that replaces the screen. A second request is ignored until the first ends. */
    private fun exclusive(body: suspend () -> Unit) {
        if (isBusy) return
        isBusy = true
        attempt {
            try {
                body()
            } finally {
                isBusy = false
            }
        }
    }

    private fun attempt(body: suspend () -> Unit): Job {
        problem = null
        return scope.launch {
            try {
                body()
            } catch (error: SalepCoreException) {
                problem = error.code
            } catch (error: VideoException) {
                problem = error.code
            } catch (_: CannotEncode) {
                problem = CANNOT_ENCODE
            } catch (_: IOException) {
                problem = STORAGE
            }
        }
    }

    private class CannotEncode : Exception()

    companion object {
        const val CANNOT_ENCODE = "cannotEncode"
        const val STORAGE = "storage"

        /** The app that has the video only lends it out until this app closes. */
        const val NOT_KEPT = "notKept"
        const val UNSAVED = "unsaved"

        private const val OPEN_PROJECT = "openProject"
    }
}
