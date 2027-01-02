// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind
import io.github.gnsic.salep.media.Shown
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Choice
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.IconButton
import io.github.gnsic.salep.ui.kit.Icons
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.TopBar
import io.github.gnsic.salep.ui.kit.Type

/** The window that is open above the editor. */
private enum class Window { NONE, CANVAS, RATE, VIDEO, ADD_LAYER, LAYERS, VOLUME, NEW_TEXT, TEXT }

/** Returns what opens the system's file picker. */
@Composable
private fun rememberPicker(vararg types: String, onPick: (Uri) -> Unit): () -> Unit {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) onPick(it) }
    return { picker.launch(arrayOf(*types)) }
}

@Composable
fun EditorScreen(model: AppModel, project: ProjectState, isSaved: Boolean, presets: List<CanvasPreset>) {
    var window by rememberSaveable { mutableStateOf(Window.NONE) }
    var isTransforming by rememberSaveable { mutableStateOf(false) }
    val pickVideo = rememberPicker("video/*") { model.import(it, TrackKind.VIDEO, onLayer = false) }
    val pickLayer = mapOf(
        TrackKind.VIDEO to rememberPicker("video/*") { model.import(it, TrackKind.VIDEO, onLayer = true) },
        TrackKind.IMAGE to rememberPicker("image/*") { model.import(it, TrackKind.IMAGE, onLayer = true) },
        // Android does not count every Ogg file as sound.
        TrackKind.AUDIO to rememberPicker("audio/*", "application/ogg") { model.import(it, TrackKind.AUDIO, onLayer = true) },
    )
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        if (uri != null) model.export(uri)
    }
    BackHandler { model.leaveEditor() }
    if (model.isPlaying) LaunchedEffect(model) { while (true) withFrameNanos { model.followPlayback() } }

    val track = project.trackOf(model.selected)
    val clip = project.clip(model.selected)
    val hasPicture = track != null && track.kind != TrackKind.AUDIO
    LaunchedEffect(hasPicture) { if (!hasPicture) isTransforming = false }
    BackHandler(isTransforming) { isTransforming = false }

    // Nobody touches the screen while watching or waiting.
    Column(if (model.isPlaying || model.export is Export.Running) Modifier.fillMaxSize().keepScreenOn() else Modifier.fillMaxSize()) {
        TopBar(project.name, { model.leaveEditor() }, stringResource(R.string.back)) {
            IconButton(Icons.Undo, stringResource(R.string.undo), model::undo, project.canUndo)
            IconButton(Icons.Redo, stringResource(R.string.redo), model::redo, project.canRedo)
            Button(stringResource(R.string.export), { filePicker.launch("${project.name}.mp4") }, enabled = project.length > 0)
        }
        if (!isSaved) {
            Row(
                Modifier.fillMaxWidth().background(Palette.panel).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ErrorText(stringResource(R.string.not_saved), Modifier.weight(1f))
                Button(stringResource(R.string.save_again), model::retrySave)
            }
        }
        PreviewArea(model, project.canvas, Modifier.weight(1f))
        if (project.length > 0) {
            FrameControls(model, project)
            Timeline(model, project)
        }
        if (isTransforming && hasPicture) {
            TransformPanel(model) { isTransforming = false }
        } else {
            // Otherwise the tools of a clip could start in the middle.
            key(track?.kind) {
                Tools {
                    if (clip != null && track != null) {
                        ClipTools(model, track, clip, { window = it }) {
                            model.goToSelected()
                            isTransforming = true
                        }
                    } else {
                        ProjectTools(project) {
                            // Without any videos there is nothing to choose between.
                            val hasVideo = project.assets.any { asset -> asset.kind == TrackKind.VIDEO }
                            if (it == Window.VIDEO && !hasVideo) pickVideo() else window = it
                        }
                    }
                }
            }
        }
    }

    val problem = model.problem
    val dismiss = {
        window = Window.NONE
        model.clearProblem()
    }
    when {
        window == Window.CANVAS -> CanvasDialog(model, project.canvas, presets, dismiss)
        window == Window.RATE -> RateDialog(model, project.timebase, dismiss)
        window == Window.VIDEO -> VideoDialog(model, project, pickVideo) { window = Window.NONE }
        window == Window.ADD_LAYER ->
            AddLayerDialog(model, project, { pickLayer.getValue(it)() }, onText = { window = Window.NEW_TEXT }, dismiss)
        window == Window.LAYERS -> LayersDialog(model, project, dismiss)
        window == Window.VOLUME && track != null -> VolumeDialog(model, project, track, dismiss)
        window == Window.NEW_TEXT -> TextDialog(model, null, dismiss)
        window == Window.TEXT && clip?.text != null -> TextDialog(model, clip, dismiss)
        model.importProgress != null -> ImportDialog(model)
        model.export != null -> ExportDialog(model)
        model.hasWrongColors -> ColorsDialog(model)
        problem == AppModel.UNSAVED -> LeaveDialog(model)
        problem != null -> ProblemDialog(problem, model::clearProblem)
    }
}

@Composable
private fun CanvasDialog(model: AppModel, current: Canvas, presets: List<CanvasPreset>, onDismiss: () -> Unit) {
    val canvas = rememberCanvasPickerState(current, presets)
    ClearProblemOnChange(model, canvas.canvas)
    Dialog(
        stringResource(R.string.canvas),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(stringResource(R.string.change_canvas), { model.setCanvas(canvas.canvas, onDismiss) }, kind = ButtonKind.Main)
        },
    ) {
        CanvasPicker(canvas, presets)
        model.problem?.let { ErrorText(problemText(it)) }
    }
}

@Composable
private fun RateDialog(model: AppModel, current: Timebase, onDismiss: () -> Unit) {
    var timebase by rememberSaveable { mutableStateOf(current) }
    ClearProblemOnChange(model, timebase)
    Dialog(
        stringResource(R.string.frame_rate_title),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(stringResource(R.string.change_frame_rate), { model.setTimebase(timebase, onDismiss) }, kind = ButtonKind.Main)
        },
    ) {
        Label(stringResource(R.string.change_frame_rate_explanation), style = Type.small)
        RatePicker(timebase) { timebase = it }
        model.problem?.let { ErrorText(problemText(it)) }
    }
}

@Composable
private fun LeaveDialog(model: AppModel) {
    Dialog(
        stringResource(R.string.leave_title),
        model::clearProblem,
        actions = {
            Button(stringResource(R.string.stay), model::clearProblem)
            Button(stringResource(R.string.leave), { model.leaveEditor(evenIfUnsaved = true) }, kind = ButtonKind.Danger)
        },
    ) { Label(stringResource(R.string.leave_explanation)) }
}

/** The canvas in its real shape, with the current frame on it. */
@Composable
private fun PreviewArea(model: AppModel, canvas: Canvas, modifier: Modifier) {
    val description = stringResource(R.string.preview)
    var width by remember { mutableIntStateOf(0) }
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .aspectRatio(canvas.width.toFloat() / canvas.height)
                .border(1.dp, Palette.line)
                .padding(1.dp)
                .onSizeChanged { width = it.width }
                .semantics { contentDescription = description },
        ) {
            // Without the clip, Android 10 also clears everything around the surface.
            AndroidExternalSurface(Modifier.fillMaxSize().clipToBounds()) {
                onSurface { surface, width, height ->
                    model.attachPreview(surface, width, height)
                    surface.onChanged { newWidth, newHeight -> model.attachPreview(this, newWidth, newHeight) }
                    surface.onDestroyed { model.detachPreview() }
                }
            }
            PictureOutline(model, canvas, Modifier.matchParentSize())
        }
        // Fingers can also start beside a picture that fills the canvas.
        val haptics = LocalHapticFeedback.current
        Box(Modifier.matchParentSize().pointerInput(model, canvas) { movePicture(model, canvas, haptics) { width } })
        val message = when (model.shown) {
            Shown.MISSING -> R.string.video_missing
            Shown.FAILED -> R.string.video_failed
            Shown.PICTURE, Shown.GAP -> if (model.isMissingSound) R.string.sound_failed else null
        }
        if (message != null) {
            ErrorText(stringResource(message), Modifier.background(Palette.panel).padding(12.dp))
        } else if (model.isPlaying && model.isSlow) {
            val place = Modifier.align(Alignment.BottomCenter).background(Palette.panel).padding(12.dp)
            Label(stringResource(R.string.preview_slow), place, Type.small)
        }
    }
}

@Composable
private fun FrameControls(model: AppModel, project: ProjectState) {
    val frame = model.frame
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(Icons.PreviousFrame, stringResource(R.string.previous_frame), { model.seek(frame - 1) }, frame > 0)
        if (model.isPlaying) {
            IconButton(Icons.Pause, stringResource(R.string.pause), model::pause)
        } else {
            IconButton(Icons.Play, stringResource(R.string.play), model::play)
        }
        IconButton(Icons.NextFrame, stringResource(R.string.next_frame), { model.seek(frame + 1) }, frame < project.length - 1)
        Label(model.timecode, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1)
        Button(stringResource(R.string.split), model::split, enabled = model.clipToSplit() != null)
    }
}

/** Always one row. If it grew when a clip is selected, the clip would move away under the finger. */
@Composable
private fun Tools(content: @Composable () -> Unit) {
    val description = stringResource(R.string.tools)
    Row(
        Modifier.fillMaxWidth().semantics { contentDescription = description }.background(Palette.panel).horizontalScroll(rememberScrollState()).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun ProjectTools(project: ProjectState, open: (Window) -> Unit) {
    Button(
        stringResource(R.string.add_video),
        { open(Window.VIDEO) },
        kind = if (project.length == 0L) ButtonKind.Main else ButtonKind.Normal,
    )
    Button(stringResource(R.string.add_layer), { open(Window.ADD_LAYER) })
    if (project.tracks.count { it.clips.isNotEmpty() } > 1) Button(stringResource(R.string.layers), { open(Window.LAYERS) })
    Button(stringResource(R.string.canvas_button, sizeText(project.canvas)), { open(Window.CANVAS) })
    Button(rateText(project.timebase), { open(Window.RATE) })
}

@Composable
private fun ClipTools(model: AppModel, track: Track, clip: Clip, open: (Window) -> Unit, onTransform: () -> Unit) {
    if (track.kind == TrackKind.TEXT) {
        Button(stringResource(R.string.edit_text), { open(Window.TEXT) })
    } else if (track.kind != TrackKind.AUDIO) {
        // These also put a picture back in the middle that has been moved.
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((fills, label) in listOf(false to R.string.fit, true to R.string.fill)) {
                Choice(clip.fills == fills, { model.setFills(clip.id, fills) }) { Label(stringResource(label)) }
            }
        }
    }
    if (track.kind != TrackKind.AUDIO) Button(stringResource(R.string.transform), onTransform)
    Button(stringResource(R.string.delete), { model.deleteSelected(closeGap = false) })
    Button(stringResource(R.string.delete_and_close_gap), { model.deleteSelected(closeGap = true) })
    if (track.kind.hasSound) Button(stringResource(R.string.volume, track.volume), { open(Window.VOLUME) })
}

/** A video that is already in the project can be used again without reading it again. */
@Composable
private fun VideoDialog(model: AppModel, project: ProjectState, onPick: () -> Unit, onDismiss: () -> Unit) {
    Dialog(
        stringResource(R.string.add_video),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(
                stringResource(R.string.from_phone),
                {
                    onDismiss()
                    onPick()
                },
                kind = ButtonKind.Main,
            )
        },
    ) {
        Label(stringResource(R.string.videos_in_project), style = Type.small)
        for (asset in project.assets.filter { it.kind == TrackKind.VIDEO }) {
            Button(asset.name, { model.insert(asset.id, onDismiss) }, Modifier.fillMaxWidth(), enabled = asset.hasIndex)
        }
    }
}

@Composable
private fun ImportDialog(model: AppModel) {
    val isVideo = model.importKind == TrackKind.VIDEO
    Dialog(
        stringResource(if (isVideo) R.string.reading_video else R.string.reading_file),
        model::cancelImport,
        actions = { Button(stringResource(R.string.cancel), model::cancelImport) },
    ) {
        val percent = ((model.importProgress ?: 0f) * 100).toInt()
        Label(if (isVideo) stringResource(R.string.reading_explanation, percent) else stringResource(R.string.reading_file_explanation))
    }
}

@Composable
private fun ExportDialog(model: AppModel) {
    when (val export = model.export) {
        // Only the button ends it. A touch beside the window must not throw away half an hour of work.
        is Export.Running -> Dialog(
            stringResource(R.string.exporting),
            onDismiss = {},
            actions = { Button(stringResource(R.string.cancel), model::cancelExport) },
        ) {
            Label(stringResource(R.string.export_progress, (export.done * 100 / export.length).toInt()), style = Type.title)
            Label(stringResource(R.string.export_warning))
        }
        is Export.Finished -> Dialog(
            stringResource(R.string.exported),
            model::closeExport,
            actions = { Button(stringResource(R.string.close), model::closeExport) },
        ) {
            Label(stringResource(R.string.exported_explanation, export.name))
            if (!export.hasAllSound) ErrorText(stringResource(R.string.exported_without_sound))
        }
        null -> Unit
    }
}

@Composable
private fun ColorsDialog(model: AppModel) {
    Dialog(
        stringResource(R.string.colors_title),
        model::acceptColors,
        actions = { Button(stringResource(R.string.close), model::acceptColors) },
    ) { Label(stringResource(R.string.colors_explanation)) }
}
