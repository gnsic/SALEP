// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.ui.kit.Choice
import io.github.gnsic.salep.ui.kit.Field
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.Type

data class CanvasPreset(val label: String, val canvas: Canvas)

/**
 * The common shapes, with a short side of 1080 pixels if the phone can export that.
 *
 * Otherwise it is 720, which is small enough for very old or simple encoders.
 */
fun canvasPresets(canEncode: (Canvas) -> Boolean): List<CanvasPreset> =
    listOf(16 to 9, 9 to 16, 1 to 1, 4 to 5).map { (across, down) ->
        val (large, small) = listOf(1080, 720).map { side ->
            val unit = side / minOf(across, down)
            Canvas(across * unit, down * unit)
        }
        CanvasPreset("$across:$down", if (canEncode(large)) large else small)
    }

/** What is chosen in a [CanvasPicker]. The fields always hold the size, also for a preset. */
class CanvasPickerState(val width: TextFieldState, val height: TextFieldState, custom: MutableState<Boolean>) {
    var custom by custom

    /** An empty field counts as 0, which Rust refuses. */
    var canvas: Canvas
        get() = Canvas(width.text.toString().toIntOrNull() ?: 0, height.text.toString().toIntOrNull() ?: 0)
        set(value) {
            width.setTextAndPlaceCursorAtEnd(value.width.toString())
            height.setTextAndPlaceCursorAtEnd(value.height.toString())
        }
}

@Composable
fun rememberCanvasPickerState(initial: Canvas, presets: List<CanvasPreset>): CanvasPickerState {
    val width = rememberTextFieldState(initial.width.toString())
    val height = rememberTextFieldState(initial.height.toString())
    val custom = rememberSaveable { mutableStateOf(presets.none { it.canvas == initial }) }
    return remember(width, height, custom) { CanvasPickerState(width, height, custom) }
}

@Composable
fun CanvasPicker(state: CanvasPickerState, presets: List<CanvasPreset>) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((label, preset) in presets) {
                CanvasChoice(label, sizeText(preset), preset, !state.custom && state.canvas == preset) {
                    state.custom = false
                    state.canvas = preset
                }
            }
            CanvasChoice(
                stringResource(R.string.canvas_custom),
                stringResource(R.string.canvas_any_size),
                state.canvas,
                state.custom,
            ) { state.custom = true }
        }
        if (state.custom) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Field(stringResource(R.string.canvas_width), state.width, Modifier.weight(1f), digits = true)
                Field(stringResource(R.string.canvas_height), state.height, Modifier.weight(1f), digits = true)
            }
        }
    }
}

@Composable
private fun CanvasChoice(label: String, detail: String, shape: Canvas, selected: Boolean, onClick: () -> Unit) {
    Choice(selected, onClick) {
        Spacer(Modifier.size(40.dp).canvasShape(shape))
        Spacer(Modifier.height(8.dp))
        Label(label)
        Label(detail, style = Type.small)
    }
}

@Composable
fun sizeText(canvas: Canvas): String = stringResource(R.string.canvas_size, canvas.width, canvas.height)

/** Draws an empty canvas in its real proportions, as large as fits. */
fun Modifier.canvasShape(canvas: Canvas): Modifier = drawBehind {
    if (canvas.width < 1 || canvas.height < 1) return@drawBehind
    val line = 1.dp.toPx()
    val scale = minOf((size.width - line) / canvas.width, (size.height - line) / canvas.height)
    val shape = Size(maxOf(canvas.width * scale, line), maxOf(canvas.height * scale, line))
    val corner = Offset((size.width - shape.width) / 2, (size.height - shape.height) / 2)
    drawRect(Palette.picture, corner, shape)
    drawRect(Palette.line, corner, shape, style = Stroke(line))
}
