// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.IconButton
import io.github.gnsic.salep.ui.kit.Icons
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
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
        val emptyCanvas = stringResource(R.string.empty_canvas)
        Spacer(
            Modifier.weight(1f).fillMaxWidth().padding(16.dp).canvasShape(project.canvas)
                .semantics { contentDescription = emptyCanvas },
        )
        Row(
            Modifier.fillMaxWidth().background(Palette.panel).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(stringResource(R.string.canvas_button, sizeText(project.canvas)), { choosingCanvas = true })
            Label(rateText(project.timebase), style = Type.small)
        }
    }

    val problem = model.problem
    val dismiss = {
        choosingCanvas = false
        model.clearProblem()
    }
    when {
        choosingCanvas -> CanvasDialog(model, project.canvas, presets, dismiss)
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
