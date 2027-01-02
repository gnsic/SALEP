// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.media.typeface
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Choice
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.Field
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.Slider
import io.github.gnsic.salep.ui.kit.Type

private val FontNames = listOf(
    Font.SANS to R.string.font_sans,
    Font.BOLD to R.string.font_bold,
    Font.SERIF to R.string.font_serif,
    Font.MONO to R.string.font_mono,
    Font.CONDENSED to R.string.font_condensed,
    Font.CURSIVE to R.string.font_cursive,
)

private val AlignNames = listOf(
    Align.LEFT to R.string.align_left,
    Align.CENTER to R.string.align_center,
    Align.RIGHT to R.string.align_right,
)

private val Colors = listOf(
    0xFFFFFF to R.string.color_white,
    0x9E9E9E to R.string.color_grey,
    0x000000 to R.string.color_black,
    0xE53935 to R.string.color_red,
    0xFB8C00 to R.string.color_orange,
    0xFFD54F to R.string.color_yellow,
    0x43A047 to R.string.color_green,
    0x1E88E5 to R.string.color_blue,
    0x8E24AA to R.string.color_purple,
    0xF48FB1 to R.string.color_pink,
)

/** Changes the text of [clip], or adds a new one at the playhead without it. */
@Composable
fun TextDialog(model: AppModel, clip: Clip?, onDismiss: () -> Unit) {
    val old = clip?.text
    val words = rememberTextFieldState(old?.text.orEmpty())
    var font by rememberSaveable { mutableStateOf(old?.font ?: Font.SANS) }
    var size by rememberSaveable { mutableIntStateOf(old?.size ?: NEW_SIZE) }
    var color by rememberSaveable { mutableIntStateOf(old?.color ?: Colors[0].first) }
    var align by rememberSaveable { mutableStateOf(old?.align ?: Align.CENTER) }
    ClearProblemOnChange(model, words.text, font, size, color, align)
    Dialog(
        stringResource(if (clip == null) R.string.add_text else R.string.edit_text),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(
                stringResource(if (clip == null) R.string.add_text else R.string.save),
                {
                    val text = Text(words.text.toString(), font, size, color, align)
                    if (clip == null) model.addText(text, onDismiss) else model.setText(clip.id, text, onDismiss)
                },
                kind = ButtonKind.Main,
                enabled = words.text.isNotBlank(),
            )
        },
    ) {
        Field(stringResource(R.string.words), words, mostLetters = MOST_LETTERS)
        model.problem?.let { ErrorText(problemText(it)) }
        Options(stringResource(R.string.font)) {
            for ((value, name) in FontNames) {
                Choice(font == value, { font = value }) {
                    Label(stringResource(name), style = Type.body.copy(fontFamily = FontFamily(typeface(value))))
                }
            }
        }
        Column {
            val percent = size / PERCENT
            Label(stringResource(R.string.text_size, percent), style = Type.small)
            Slider(stringResource(R.string.text_size, percent), percent, 2..60, step = 1, onChange = { size = it * PERCENT })
        }
        Options(stringResource(R.string.color)) {
            for ((value, name) in Colors) {
                val description = stringResource(name)
                Choice(color == value, { color = value }, Modifier.semantics { contentDescription = description }) {
                    Spacer(Modifier.size(24.dp).background(Color(OPAQUE or value), CircleShape).border(1.dp, Palette.line, CircleShape))
                }
            }
        }
        Options(stringResource(R.string.align)) {
            for ((value, name) in AlignNames) Choice(align == value, { align = value }) { Label(stringResource(name)) }
        }
    }
}

@Composable
private fun Options(title: String, choices: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Label(title, style = Type.small)
        FlowRow(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { choices() }
    }
}

private const val MOST_LETTERS = 500
private const val OPAQUE = 0xFF shl 24

/** Sizes are in millionths of the canvas's shorter side. */
private const val PERCENT = 10_000
private const val NEW_SIZE = 12 * PERCENT
