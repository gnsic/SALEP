// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Curve
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.KeyInfo
import io.github.gnsic.salep.core.Landing
import io.github.gnsic.salep.core.NativeCore
import io.github.gnsic.salep.core.Part
import io.github.gnsic.salep.core.PictureMove
import io.github.gnsic.salep.core.Project
import io.github.gnsic.salep.core.ProjectEntry
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.Property
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.SavedProject
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Thumbnail
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.core.TrackKind
import io.github.gnsic.salep.media.AudioFocus
import io.github.gnsic.salep.media.ExportException
import io.github.gnsic.salep.media.ExportFile
import io.github.gnsic.salep.media.Exporter
import io.github.gnsic.salep.media.Filmstrip
import io.github.gnsic.salep.media.ImageFile
import io.github.gnsic.salep.media.Playback
import io.github.gnsic.salep.media.Preview
import io.github.gnsic.salep.media.Shown
import io.github.gnsic.salep.media.SoundFile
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
import org.json.JSONObject

sealed interface Screen {
    /** [entries] is null until the list has been read. */
    data class Projects(val entries: List<ProjectEntry>?) : Screen

    data class Licenses(val paragraphs: List<String>) : Screen

    data class NewProject(val number: Int, val presets: List<CanvasPreset>) : Screen

    /** [isSaved] is false when the last edit could not be written to disk. */
    data class Editor(
        val project: ProjectState,
        val isSaved: Boolean,
        val presets: List<CanvasPreset>,
    ) : Screen
}

/** A [clip] that a finger holds by its [grip], and where it would be if it let go now. */
data class Drag(val clip: Clip, val grip: Grip, val landing: Landing, val isDropped: Boolean = false)

/** The keys of [clip] at frame [from] that a finger holds, and the frame [to] where they would be now. */
data class KeyDrag(val clip: Long, val from: Long, val to: Long, val isDropped: Boolean = false)

/** What the last export is doing. */
sealed interface Export {
    /** [done] of [length] frames are in the file. */
    data class Running(val done: Long, val length: Long) : Export

    /** The file [name] is ready. Without [hasAllSound], a part of it is silent. */
    data class Finished(val name: String, val hasAllSound: Boolean) : Export
}

/**
 * What is on screen, and everything a screen can ask for.
 *
 * All file and Rust work runs on one background thread, in the order it was asked for.
 * A screen shows an edit only after it was saved.
 */
class AppModel(private val app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {
    private val store = ProjectStore(File(app.filesDir, "projects"))
    private val disk = Dispatchers.IO.limitedParallelism(1)

    // Never cancelled, so an edit that was asked for just before the app closes still happens.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var project: SavedProject? = null
    private var preview: Preview? = null
    private var filmstrip: Filmstrip? = null
    private val focus = AudioFocus(app, ::pause)
    private var playback: Playback? = null

    /** What is playing now. */
    private var run: Playback.Run? by mutableStateOf(null)
    private var importJob: Job? = null
    private var exportJob: Job? = null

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

    /** Whether [frame] has more videos than this phone can decode together. */
    var isSlow by mutableStateOf(false)
        private set

    val isPlaying: Boolean get() = run != null

    /** Whether the sound of a video could not be played since playback last started. */
    var isMissingSound by mutableStateOf(false)
        private set

    /** The clip that the clip tools work on. */
    var selected: Long? by mutableStateOf(null)
        private set

    /** What a finger is doing to a clip, until the edit that it ends with is saved. */
    var drag: Drag? by mutableStateOf(null)
        private set

    /** Where fingers move the selected picture, until the edit that it ends with is saved. */
    var picture: PictureMove? by mutableStateOf(null)
        private set
    private var isPictureDropped = false

    /** What a finger is doing to keys, until the edit that it ends with is saved. */
    var keyDrag: KeyDrag? by mutableStateOf(null)
        private set

    /** Whether a finger holds something that an edit could take away. */
    private val isHolding: Boolean get() = drag != null || picture != null || keyDrag != null

    /** Goes up with every new thumbnail. Read it before [thumbnail] to draw again when one is ready. */
    var newThumbnails by mutableIntStateOf(0)
        private set

    /** From 0 to 1 while a file is being read, and null otherwise. Only videos take long. */
    var importProgress: Float? by mutableStateOf(null)
        private set

    /** What kind of file is being read. */
    var importKind by mutableStateOf(TrackKind.VIDEO)
        private set

    /** True after importing an HDR video that this phone cannot convert. */
    var hasWrongColors by mutableStateOf(false)
        private set

    var export: Export? by mutableStateOf(null)
        private set

    init {
        exclusive {
            val wasExporting = withContext(disk) { ExportFile.cleanUp(app) }
            // After Android stopped the app in the background, go back to the same project.
            val number = savedState.get<Int>(OPEN_PROJECT)
            if (number == null) showProjects() else openNow(number)
            if (wasExporting) problem = EXPORT_STOPPED
        }
    }

    fun clearProblem() {
        problem = null
    }

    fun newProject() = exclusive {
        screen = withContext(disk) { Screen.NewProject(store.nextNumber(), presets) }
    }

    fun showList() = exclusive { showProjects() }

    fun showLicenses() = exclusive {
        screen = withContext(disk) {
            Screen.Licenses(LICENSE_FILES.flatMap { name -> paragraphs(app.assets.open(name).bufferedReader().use { it.readText() }) })
        }
    }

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

    fun undo() {
        if (editor?.undoChangesRate == true) pause()
        edit { if (it.state.canUndo) it.undo() }
    }

    fun redo() {
        if (editor?.redoChangesRate == true) pause()
        edit { if (it.state.canRedo) it.redo() }
    }

    fun retrySave() = edit { it.save() }

    fun setCanvas(canvas: Canvas, onDone: () -> Unit) = edit(onDone) {
        checkCanvas(canvas)
        it.apply(Command.setCanvas(canvas))
    }

    /** Pauses first, because playback counts frames. */
    fun setTimebase(timebase: Timebase, onDone: () -> Unit) {
        pause()
        edit(onDone) { it.apply(Command.setTimebase(timebase)) }
    }

    fun setFills(clip: Long, fills: Boolean) = edit { it.apply(Command.setPlacement(clip, fills)) }

    /**
     * The clip that [split] cuts: the selected one if the playhead is in it, and otherwise the one on the
     * lowest video layer. At the first frame of a clip there is a cut already.
     */
    fun clipToSplit(): Clip? {
        val state = editor ?: return null
        val isHere = { clip: Clip -> frame > clip.start && frame < clip.end }
        return state.clip(selected)?.takeIf(isHere) ?: state.clipAt(frame)?.takeIf(isHere)
    }

    /** Cuts a clip at the playhead in two. */
    fun split() {
        val at = frame
        val clip = clipToSplit() ?: return
        edit { it.apply(Command.split(clip.id, at)) }
    }

    /** Removes the selected clip. With [closeGap], later clips move up to take its place. */
    fun deleteSelected(closeGap: Boolean) {
        val clip = selected ?: return
        edit { it.apply(Command.delete(clip, closeGap)) }
    }

    /** Adds another clip of a video that is already in the project. */
    fun insert(asset: Long, onDone: () -> Unit) {
        val at = frame
        attempt {
            addClip { it.insert(asset, at) }
            onDone()
        }
    }

    /** Adds another clip of a file that is already in the project, at the playhead and on its own layer. */
    fun insertOnLayer(asset: Long, onDone: () -> Unit) = addOnLayer(onDone) { project, at ->
        project.apply(Command.addToLayer(asset, at))
    }

    fun addText(text: Text, onDone: () -> Unit) = addOnLayer(onDone) { project, at -> project.apply(Command.addText(text, at)) }

    private fun addOnLayer(onDone: () -> Unit, change: (SavedProject, Long) -> Unit) {
        val at = frame
        attempt {
            addClip(selects = true) { change(it, at) }
            onDone()
        }
    }

    fun setText(clip: Long, text: Text, onDone: () -> Unit) = edit(onDone) { it.apply(Command.setText(clip, text)) }

    fun setVolume(layer: Long, percent: Int) = edit { it.apply(Command.setVolume(layer, percent)) }

    fun moveLayer(layer: Long, up: Boolean) = edit { it.apply(Command.moveTrack(layer, up)) }

    fun deleteLayer(layer: Long) = edit { it.apply(Command.deleteTrack(layer)) }

    fun select(clip: Long?) {
        selected = clip
    }

    /** The selected clip, if it has a picture and the preview shows it now. */
    private fun selectedPicture(): Clip? {
        val track = editor?.trackOf(selected)?.takeIf { it.kind != TrackKind.AUDIO } ?: return null
        return track.clipAt(frame)?.takeIf { it.id == selected }
    }

    fun canMovePicture(): Boolean = !isHolding && export == null && selectedPicture() != null

    /**
     * Shows the selected picture after a [gesture]. Nothing changes until [dropPicture]. Rust decides
     * where it goes.
     */
    fun movePicture(gesture: Gesture, threshold: Long) = changePicture { project, clip ->
        project.movePicture(clip, frame, gesture, threshold)
    }

    /**
     * Shows the selected picture with another number: [value] in hundredths, or [value] more than it has
     * now with [isStep]. Nothing changes until [dropPicture].
     */
    fun adjustPicture(part: Part, value: Long, isStep: Boolean) = changePicture { project, clip ->
        project.adjustPicture(clip, frame, part, value, isStep)
    }

    private fun changePicture(change: (SavedProject, Clip) -> PictureMove) {
        if (isPictureDropped || drag != null || keyDrag != null || export != null) return
        pause()
        val editing = project ?: return
        val state = editor ?: return
        val clip = selectedPicture() ?: return cancelPicture()
        try {
            picture = change(editing, clip)
        } catch (_: SalepCoreException) {
            // An undo that was still running has taken the clip away.
            return cancelPicture()
        }
        preview?.show(editing, state, frame, picture)
    }

    /** Makes the edit that the fingers have been showing, as one undo step. */
    fun dropPicture() {
        val dropped = picture?.takeIf { !isPictureDropped } ?: return
        isPictureDropped = true
        attempt {
            try {
                editNow { it.apply(Command.drop(dropped)) }
            } finally {
                isPictureDropped = false
                picture = null
                seek(frame)
            }
        }
    }

    /** Puts the picture back after Android has taken the touch away. */
    fun cancelPicture() {
        if (picture == null || isPictureDropped) return
        picture = null
        seek(frame)
    }

    /** Where the selected picture is on the canvas. It is null if there is none, and during playback. */
    fun shownPicture(): PictureMove? {
        picture?.let { return it }
        if (isPlaying) return null
        val clip = selectedPicture() ?: return null
        return try {
            project?.movePicture(clip, frame, Gesture(0, 0), threshold = 0)
        } catch (_: SalepCoreException) {
            // An edit has just removed it. The new state arrives in a moment.
            null
        }
    }

    /** What to show about the keys of the selected picture at the playhead. It is null during playback. */
    fun keyInfo(property: Property): KeyInfo? {
        if (isPlaying) return null
        val clip = selectedPicture() ?: return null
        return try {
            project?.keyInfo(clip.id, property, frame)
        } catch (_: SalepCoreException) {
            // An edit has just removed it. The new state arrives in a moment.
            null
        }
    }

    /** Adds a key at the playhead, or deletes the one that is there. */
    fun toggleKey(property: Property) = editKeys { clip, frame ->
        if (keyInfo(property)?.isKey == true) Command.deleteKey(clip, frame, property) else Command.addKey(clip, frame, property)
    }

    /** Changes how the property gets from the key at or before the playhead to the next one. */
    fun setCurve(property: Property, curve: Curve) = editKeys { clip, frame -> Command.setCurve(clip, frame, property, curve) }

    /** Deletes all keys. The picture stays as it is at the playhead. */
    fun clearKeys(property: Property) = editKeys { clip, frame -> Command.clearKeys(clip, frame, property) }

    private fun editKeys(command: (Long, Long) -> JSONObject) {
        pause()
        val clip = selectedPicture() ?: return
        val change = command(clip.id, frame)
        edit { it.apply(change) }
    }

    /** Goes to the nearest frame of the selected clip, so that its picture can be changed. */
    fun goToSelected() {
        val clip = editor?.clip(selected) ?: return
        if (frame !in clip.start until clip.end) seek(frame.coerceIn(clip.start, clip.end - 1))
    }

    /** Picks up the keys of [clip] at frame [from]. Nothing changes until [dropKeys]. */
    fun startKeyDrag(clip: Long, from: Long) {
        if (isHolding || export != null) return
        pause()
        keyDrag = KeyDrag(clip, from, from)
    }

    /** Shows the keys where they would be if the finger let go at [to]. Rust decides where that is. */
    fun dragKeysTo(to: Long, threshold: Long) {
        val dragging = keyDrag?.takeIf { !it.isDropped } ?: return
        val landing = try {
            project?.dragKey(dragging.clip, dragging.from, to, frame, threshold) ?: return
        } catch (_: SalepCoreException) {
            // An undo that was still running has taken the keys away.
            return cancelKeyDrag()
        }
        if (landing != dragging.to) keyDrag = dragging.copy(to = landing)
    }

    /** Makes the edit that the finger has been showing, as one undo step. */
    fun dropKeys() {
        val dropped = keyDrag?.copy(isDropped = true) ?: return
        keyDrag = dropped
        attempt {
            try {
                editNow { it.apply(Command.moveKeys(dropped.clip, dropped.from, dropped.to)) }
            } finally {
                keyDrag = null
            }
        }
    }

    fun cancelKeyDrag() {
        if (keyDrag?.isDropped == false) keyDrag = null
    }

    /** Starts to move or trim [clip]. Nothing changes until [drop]. */
    fun startDrag(clip: Clip, grip: Grip) {
        if (isHolding) return
        pause()
        selected = clip.id
        drag = Drag(clip, grip, Landing(if (grip == Grip.END) clip.end else clip.start, clip))
    }

    /** Shows the clip as it would be if the finger let go at [to]. Rust decides where that is. */
    fun dragTo(to: Long, threshold: Long) {
        val dragging = drag?.takeIf { !it.isDropped } ?: return
        val landing = try {
            project?.drag(dragging.clip, dragging.grip, to, frame, threshold) ?: return
        } catch (_: SalepCoreException) {
            // An undo that was still running has taken the clip away.
            return cancelDrag()
        }
        if (landing.to != dragging.landing.to) drag = dragging.copy(landing = landing)
    }

    /** Makes the edit that the finger has been showing, as one undo step, and goes to [playhead]. */
    fun drop(playhead: Long, onDone: () -> Unit) {
        val dropped = drag?.copy(isDropped = true) ?: return
        drag = dropped
        attempt {
            try {
                editNow { it.apply(Command.drop(dropped.clip.id, dropped.grip, dropped.landing.to)) }
                seek(playhead)
            } finally {
                drag = null
                onDone()
            }
        }
    }

    /** Forgets a drag that Android took away, for example because a call came in. */
    fun cancelDrag() {
        if (drag?.isDropped == false) drag = null
    }

    /** Where the playhead lands near [to]: on a cut, if one is within [threshold] frames. */
    fun snap(to: Long, threshold: Long): Long = project?.snap(to, threshold) ?: to

    /** The thumbnails of [clip] between two frames, each for at least [atLeast] frames. */
    fun thumbnails(clip: Clip, from: Long, to: Long, atLeast: Long): List<Thumbnail> = try {
        project?.filmstrip(clip, from, to, atLeast).orEmpty()
    } catch (_: SalepCoreException) {
        // An edit has just removed the video. The new state arrives in a moment.
        emptyList()
    }

    /** Makes [wanted], the most urgent first, and nothing else any more. */
    fun wantThumbnails(wanted: List<Thumbnail>, height: Int) {
        val editing = project ?: return
        filmstrip?.want(editing, editor?.assets.orEmpty(), wanted, height)
    }

    fun thumbnail(thumbnail: Thumbnail, height: Int): ImageBitmap? =
        filmstrip?.picture(thumbnail.asset, thumbnail.sourceFrame, height)

    fun rulerStep(atLeast: Long): Long = project?.rulerStep(atLeast) ?: atLeast

    fun timecodeAt(frame: Long): String = project?.timecode(frame).orEmpty()

    /** Plays from the playhead, or from the start if it is at the end. */
    fun play() {
        val editing = project ?: return
        val state = editor?.takeIf { it.length > 0 } ?: return
        if (isPlaying || isHolding) return
        if (!focus.take()) {
            problem = NO_SOUND
            return
        }
        isMissingSound = false
        if (frame == state.length - 1) moveTo(0)
        run = playback?.play(editing, state, frame)?.also { preview?.follow(editing, state, it) }
    }

    /** Stops playback at the frame that is heard now. */
    fun pause() {
        val playing = run ?: return
        // This has to come first. After that, the clock may not go on.
        val at = playing.frame()
        stopPlayback()
        seek(at)
    }

    private fun stopPlayback() {
        run = null
        playback?.stop()
        focus.give()
    }

    /** Moves the playhead to what is heard. The editor asks for this once per picture on the screen. */
    fun followPlayback() {
        val playing = run ?: return
        isMissingSound = playing.isMissingSound
        if (playing.hasEnded) {
            pause()
            if (playing.isRefused) problem = NO_SOUND
        } else {
            moveTo(playing.frame())
        }
    }

    /** Shows another frame, and pauses. Values outside the project go to its first or last frame. */
    fun seek(to: Long) {
        val editing = project ?: return
        val state = editor ?: return
        if (isPlaying) stopPlayback()
        moveTo(to.coerceIn(0, maxOf(state.length - 1, 0)))
        preview?.show(editing, state, frame)
    }

    private fun moveTo(to: Long) {
        if (to == frame && timecode.isNotEmpty()) return
        frame = to
        timecode = timecodeAt(to)
    }

    fun attachPreview(surface: Surface, width: Int, height: Int) {
        preview?.attach(surface, width, height)
    }

    fun detachPreview() {
        preview?.detach()
    }

    /**
     * Adds a file of [kind] on a layer at the playhead. Without [onLayer], a video goes in the gap at the
     * playhead, or at the end. The file stays where it is; the project only remembers its address.
     */
    fun import(uri: Uri, kind: TrackKind, onLayer: Boolean) {
        if (importJob?.isActive == true) return
        importProgress = 0f
        importKind = kind
        importJob = attempt {
            try {
                keepAccess(uri)
                if (kind != TrackKind.VIDEO) {
                    val media = withContext(Dispatchers.IO) {
                        if (kind == TrackKind.IMAGE) {
                            ImageFile.read(getApplication(), uri).toJson()
                        } else {
                            SoundFile.read(getApplication(), uri) { ensureActive() }.toJson()
                        }
                    }
                    val at = frame
                    addClip(selects = true) { it.importToLayer(media, index = null, at) }
                    return@attempt
                }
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
                val at = frame
                addClip(selects = onLayer) {
                    if (onLayer) it.importToLayer(info.toJson(), info.index, at) else it.import(info.toJson(), info.index, at)
                }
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

    /** Writes the project to a new video file. Nothing can be edited until it is done. */
    fun export(uri: Uri) {
        val editing = project ?: return
        val state = editor?.takeIf { it.length > 0 } ?: return
        if (export != null) return
        pause()
        export = Export.Running(0, state.length)
        // Some phones have only one decoder for large videos.
        preview?.freeDecoders()
        filmstrip?.pause()
        exportJob = attempt {
            var finished: Export? = null
            try {
                finished = withContext(Dispatchers.IO) {
                    ExportFile(getApplication(), uri).use { file ->
                        val hasAllSound = Exporter(getApplication(), editing, state).run(file) { done ->
                            ensureActive()
                            scope.launch { if (export is Export.Running) export = Export.Running(done, state.length) }
                        }
                        Export.Finished(file.name, hasAllSound)
                    }
                }
            } finally {
                export = finished
                filmstrip?.resume()
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
    }

    fun closeExport() {
        if (export is Export.Finished) export = null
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
        exportJob?.cancel()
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
        preview = Preview(getApplication()) { found ->
            scope.launch(Dispatchers.Main) {
                shown = found
                isSlow = preview?.isSlow == true
            }
        }
        playback = Playback(getApplication())
        filmstrip = Filmstrip(getApplication()) { scope.launch(Dispatchers.Main) { newThumbnails++ } }
        moveTo(0)
        selected = null
        drag = null
        keyDrag = null
        picture = null
        showEditor(withContext(disk) { editorFor(opened) })
        restoreIndexes(opened)
    }

    private fun showEditor(editor: Screen.Editor) {
        val old = this.editor?.timebase
        screen = editor
        val timebase = editor.project.timebase
        if (old != null && old != timebase) {
            // All frame numbers from before mean something else now.
            if (isPlaying) stopPlayback()
            cancelDrag()
            cancelKeyDrag()
            moveTo(timebase.frameFrom(old, frame))
        }
        if (editor.project.clip(selected) == null) selected = null
        val playing = run
        val editing = project
        if (playing != null && editing != null) {
            // Playback goes on with the new clips.
            playing.state = editor.project
            preview?.follow(editing, editor.project, playing)
        } else {
            // An edit can change the picture, or how long the project is.
            seek(frame)
        }
    }

    private fun closePreview() {
        stopPlayback()
        playback?.close()
        playback = null
        preview?.close()
        preview = null
        filmstrip?.close()
        filmstrip = null
    }

    /** Reads videos again whose index is lost or damaged. Until then the preview says so. */
    private fun restoreIndexes(opened: SavedProject) {
        val lost = opened.state.assets.filter { it.kind == TrackKind.VIDEO && !it.hasIndex }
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

    private val editor: ProjectState? get() = (screen as? Screen.Editor)?.project

    /** Makes an edit that adds one clip, and goes to its first frame. */
    private suspend fun addClip(selects: Boolean = false, change: (SavedProject) -> Unit) {
        fun clips() = editor?.tracks.orEmpty().flatMap { it.clips }
        val before = clips().mapTo(HashSet()) { it.id }
        editNow(change)
        val added = clips().firstOrNull { it.id !in before } ?: return
        seek(added.start)
        if (selects) selected = added.id
    }

    /** Ignored while a finger holds something, because the edit could take it away, and during an export. */
    private fun edit(onDone: () -> Unit = {}, change: (SavedProject) -> Unit) {
        if (isHolding || export != null) return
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
            } catch (error: ExportException) {
                // The preview shows what is wrong there.
                error.frame?.let(::seek)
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

        /** Android or the user closed the app before an export was done. */
        const val EXPORT_STOPPED = "exportStopped"

        /** Another app, or a call, does not let this one play sound. */
        const val NO_SOUND = "noSound"

        /** The app that has the video only lends it out until this app closes. */
        const val NOT_KEPT = "notKept"
        const val UNSAVED = "unsaved"

        private const val OPEN_PROJECT = "openProject"
    }
}
