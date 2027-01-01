// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.ProjectState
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
import io.github.gnsic.salep.ui.kit.Slider
import io.github.gnsic.salep.ui.kit.TopBar
import io.github.gnsic.salep.ui.kit.Type

@Composable
fun EditorScreen(model: AppModel, project: ProjectState, isSaved: Boolean, presets: List<CanvasPreset>) {
    var choosingCanvas by rememberSaveable { mutableStateOf(false) }
    BackHandler { model.leaveEditor() }

    Column(Modifier.fillMaxSize()) {
        TopBar(project.name, { model.leaveEditor() }, stringResource(R.string.back)) {
            IconButton(Icons.Undo, stringResource(R.string.undo), model::undo, project.canUndo)
            IconButton(Icons.Redo, stringResource(R.string.redo), model::redo, project.canRedo)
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
        if (project.length > 0) FrameControls(model, project.length)
        EditorTools(model, project, { choosingCanvas = true })
    }

    val problem = model.problem
    val dismiss = {
        choosingCanvas = false
        model.clearProblem()
    }
    when {
        choosingCanvas -> CanvasDialog(model, project.canvas, presets, dismiss)
        model.importProgress != null -> ImportDialog(model)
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
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .aspectRatio(canvas.width.toFloat() / canvas.height)
                .border(1.dp, Palette.line)
                .padding(1.dp)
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
        }
        val message = when (model.shown) {
            Shown.MISSING -> R.string.video_missing
            Shown.FAILED -> R.string.video_failed
            Shown.PICTURE, Shown.GAP -> null
        }
        if (message != null) ErrorText(stringResource(message), Modifier.background(Palette.panel).padding(12.dp))
    }
}

@Composable
private fun FrameControls(model: AppModel, length: Long) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(Icons.PreviousFrame, stringResource(R.string.previous_frame), { model.seek(model.frame - 1) }, model.frame > 0)
        Label(model.timecode)
        IconButton(Icons.NextFrame, stringResource(R.string.next_frame), { model.seek(model.frame + 1) }, model.frame < length - 1)
        Slider(stringResource(R.string.position), model.frame, model.timecode, length - 1, model::seek, Modifier.weight(1f))
    }
}

@Composable
private fun EditorTools(model: AppModel, project: ProjectState, onChooseCanvas: () -> Unit) {
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.import(uri)
    }
    FlowRow(
        Modifier.fillMaxWidth().background(Palette.panel).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            stringResource(R.string.add_video),
            { pickVideo.launch(arrayOf("video/*")) },
            kind = if (project.clips.isEmpty()) ButtonKind.Main else ButtonKind.Normal,
        )
        Button(stringResource(R.string.canvas_button, sizeText(project.canvas)), onChooseCanvas)
        project.clipAt(model.frame)?.let { clip ->
            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((fills, label) in listOf(false to R.string.fit, true to R.string.fill)) {
                    Choice(clip.fills == fills, { model.setFills(clip.id, fills) }) { Label(stringResource(label)) }
                }
            }
        }
        Label(rateText(project.timebase), style = Type.small)
    }
}

@Composable
private fun ImportDialog(model: AppModel) {
    Dialog(
        stringResource(R.string.reading_video),
        model::cancelImport,
        actions = { Button(stringResource(R.string.cancel), model::cancelImport) },
    ) {
        val percent = ((model.importProgress ?: 0f) * 100).toInt()
        Label(stringResource(R.string.reading_explanation, percent))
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
