// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Choice
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.Field
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.TopBar
import io.github.gnsic.salep.ui.kit.Type

@Composable
fun NewProjectScreen(model: AppModel, number: Int, presets: List<CanvasPreset>) {
    val suggestion = stringResource(R.string.unnamed_project, number)
    val name = rememberTextFieldState(suggestion)
    val canvas = rememberCanvasPickerState(presets.first().canvas, presets)
    var timebase by rememberSaveable { mutableStateOf(Timebase.FPS_30) }
    BackHandler(onBack = model::showList)
    ClearProblemOnChange(model, name.text.toString(), canvas.canvas)

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.new_project), model::showList, stringResource(R.string.back))
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Field(stringResource(R.string.name), name)
            Section(stringResource(R.string.canvas), stringResource(R.string.canvas_explanation))
            CanvasPicker(canvas, presets)
            Section(stringResource(R.string.frame_rate_title), stringResource(R.string.frame_rate_explanation))
            RatePicker(timebase) { timebase = it }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            model.problem?.let { ErrorText(problemText(it)) }
            Button(
                stringResource(R.string.create_project),
                { model.create(name.text.toString(), timebase, canvas.canvas) },
                Modifier.fillMaxWidth(),
                ButtonKind.Main,
                enabled = !model.isBusy,
            )
        }
    }
}

@Composable
fun RatePicker(selected: Timebase, onSelect: (Timebase) -> Unit) {
    FlowRow(
        Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (rate in Timebase.entries) Choice(rate == selected, { onSelect(rate) }) { Label(rate.label) }
    }
}

@Composable
private fun Section(title: String, explanation: String) {
    Column(Modifier.padding(top = 12.dp)) {
        Label(title, Modifier.semantics { heading() })
        Label(explanation, style = Type.small)
    }
}
