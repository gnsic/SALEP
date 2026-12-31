// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.then
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

private val Corner = RoundedCornerShape(4.dp)

@Composable
fun Label(text: String, modifier: Modifier = Modifier, style: TextStyle = Type.body, maxLines: Int = Int.MAX_VALUE) {
    BasicText(text, modifier, style, overflow = TextOverflow.Ellipsis, maxLines = maxLines)
}

/** Says what went wrong. Screen readers read it as soon as it appears. */
@Composable
fun ErrorText(text: String, modifier: Modifier = Modifier) {
    Label(text, modifier.semantics { liveRegion = LiveRegionMode.Polite }, Type.small.copy(color = Palette.danger))
}

enum class ButtonKind { Main, Normal, Danger }

@Composable
fun Button(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.Normal,
    enabled: Boolean = true,
) {
    val main = kind == ButtonKind.Main && enabled
    val color = when {
        !enabled -> Palette.line
        kind == ButtonKind.Main -> Palette.window
        kind == ButtonKind.Danger -> Palette.danger
        else -> Palette.text
    }
    Box(
        modifier
            .defaultMinSize(TouchTarget, TouchTarget)
            .clip(Corner)
            .background(if (main) Palette.text else Palette.control)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(label, style = Type.body.copy(color = color))
    }
}

/** [description] is for screen readers, because an icon has no text. */
@Composable
fun IconButton(icon: ImageVector, description: String, onClick: () -> Unit, enabled: Boolean = true) {
    Box(
        Modifier
            .size(TouchTarget)
            .clip(Corner)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Image(icon, null, colorFilter = ColorFilter.tint(if (enabled) Palette.text else Palette.line))
    }
}

/** One of several choices. Put all of them in a `Modifier.selectableGroup()`. */
@Composable
fun Choice(selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .defaultMinSize(TouchTarget, TouchTarget)
            .clip(Corner)
            .background(if (selected) Palette.control else Palette.panel)
            .border(if (selected) 2.dp else 1.dp, if (selected) Palette.text else Palette.line, Corner)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        content()
    }
}

private val DigitsOnly = InputTransformation.maxLengthReject(5).then {
    if (asCharSequence().any { it !in '0'..'9' }) revertAllChanges()
}

/** A single line of text. With [digits], it accepts only a whole number. */
@Composable
fun Field(label: String, text: TextFieldState, modifier: Modifier = Modifier, digits: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Label(label, style = Type.small)
        BasicTextField(
            text,
            Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label },
            inputTransformation = if (digits) DigitsOnly else null,
            textStyle = Type.body,
            keyboardOptions = KeyboardOptions(
                capitalization = if (digits) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
                keyboardType = if (digits) KeyboardType.Number else KeyboardType.Text,
                imeAction = ImeAction.Done,
            ),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(Palette.text),
            decorator = { inner ->
                Box(
                    Modifier
                        .defaultMinSize(minHeight = TouchTarget)
                        .border(if (focused) 2.dp else 1.dp, if (focused) Palette.text else Palette.line, Corner)
                        .background(Palette.panel, Corner)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) { inner() }
            },
        )
    }
}

/**
 * Chooses a whole number from 0 to [last] by touching or dragging.
 *
 * [valueText] is what screen readers say for the number.
 */
@Composable
fun Slider(description: String, value: Long, valueText: String, last: Long, onChange: (Long) -> Unit, modifier: Modifier = Modifier) {
    val change by rememberUpdatedState(onChange)
    val inset = 8.dp
    Spacer(
        modifier
            .fillMaxWidth()
            .height(TouchTarget)
            .semantics {
                contentDescription = description
                stateDescription = valueText
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), 0f..maxOf(last, 1).toFloat())
                setProgress { target ->
                    change(target.roundToLong().coerceIn(0, last))
                    true
                }
            }
            .pointerInput(last) {
                awaitEachGesture {
                    fun choose(x: Float) {
                        val share = ((x - inset.toPx()) / (size.width - 2 * inset.toPx())).coerceIn(0f, 1f)
                        change((share.toDouble() * last).roundToLong())
                    }
                    val down = awaitFirstDown()
                    choose(down.position.x)
                    down.consume()
                    drag(down.id) {
                        choose(it.position.x)
                        it.consume()
                    }
                }
            }
            .drawBehind {
                val start = inset.toPx()
                val length = size.width - 2 * start
                val at = start + if (last > 0) (value.toDouble() / last * length).toFloat() else 0f
                val line = 2.dp.toPx()
                drawLine(Palette.line, Offset(start, center.y), Offset(start + length, center.y), line)
                drawLine(Palette.text, Offset(start, center.y), Offset(at, center.y), line)
                drawCircle(Palette.text, inset.toPx(), Offset(at, center.y))
            },
    )
}

/** The title of a screen, with an optional way back and actions at the end. */
@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, backLabel: String = "", actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp).defaultMinSize(minHeight = TouchTarget),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconButton(Icons.Back, backLabel, onBack)
        Label(
            title,
            Modifier.weight(1f).padding(horizontal = 12.dp).semantics { heading() },
            Type.title,
            maxLines = 1,
        )
        actions()
    }
}
