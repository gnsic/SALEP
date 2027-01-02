// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui.kit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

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

/**
 * A number with a button on each side that makes it smaller or larger by one step. A touch on the
 * number itself calls [onType].
 *
 * Holding a button goes on and on. [onSteps] says how many steps it has been so far, below zero for
 * [less], and [onDone] comes once when the finger lifts.
 */
@Composable
fun Stepper(
    label: String,
    value: String,
    less: String,
    more: String,
    onSteps: (Long) -> Unit,
    onDone: () -> Unit,
    onType: () -> Unit,
    enabled: Boolean = true,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Label(label, Modifier.width(56.dp), Type.small, maxLines = 1)
        HoldButton("\u2212", less, enabled, { onSteps(-it) }, onDone)
        Box(
            Modifier
                .weight(1f)
                .height(TouchTarget)
                .border(1.dp, Palette.line, Corner)
                .clip(Corner)
                .clickable(enabled = enabled, role = Role.Button, onClick = onType)
                .semantics { contentDescription = "$label: $value" }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Label(value, style = Type.body.copy(color = if (enabled) Palette.text else Palette.line), maxLines = 1) }
        HoldButton("+", more, enabled, onSteps, onDone)
    }
}

/** Does one step when it is touched, and then more and more until the finger lifts. */
@Composable
private fun HoldButton(sign: String, description: String, enabled: Boolean, onSteps: (Long) -> Unit, onDone: () -> Unit) {
    val step by rememberUpdatedState(onSteps)
    val done by rememberUpdatedState(onDone)
    val touches = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(TouchTarget)
            .clip(Corner)
            .background(Palette.control)
            .indication(touches, LocalIndication.current)
            .semantics {
                contentDescription = description
                role = Role.Button
                if (!enabled) {
                    disabled()
                } else {
                    onClick {
                        step(1)
                        done()
                        true
                    }
                }
            }
            .pointerInput(enabled) {
                if (enabled) detectTapGestures(onPress = { place ->
                    val press = PressInteraction.Press(place)
                    touches.emit(press)
                    // A finger that scrolls has touched the button too. It must not change anything.
                    var isOver = withTimeoutOrNull(HOLD_MS) { tryAwaitRelease() }
                    var steps = if (isOver == false) 0L else 1L
                    try {
                        if (steps > 0) step(steps)
                        while (isOver == null) {
                            isOver = withTimeoutOrNull(REPEAT_MS) { tryAwaitRelease() }
                            if (isOver == null) step(++steps)
                        }
                    } finally {
                        if (steps > 0) done()
                        touches.tryEmit(PressInteraction.Release(press))
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) { Label(sign, style = Type.title.copy(color = if (enabled) Palette.text else Palette.line)) }
}

private const val HOLD_MS = 400L
private const val REPEAT_MS = 60L

/** What can be a part of a number with a sign and a fraction. */
private val NumberOnly = InputTransformation.maxLengthReject(10).then {
    if (asCharSequence().any { it !in '0'..'9' && it !in "-\u2212.," }) revertAllChanges()
}

private val DigitsOnly = InputTransformation.maxLengthReject(5).then {
    if (asCharSequence().any { it !in '0'..'9' }) revertAllChanges()
}

/**
 * A single line of text. With [digits], it accepts only a whole number, and with [decimal], one that
 * can have a sign and a fraction. With [mostLetters], it has several lines and takes no more than that.
 */
@Composable
fun Field(
    label: String,
    text: TextFieldState,
    modifier: Modifier = Modifier,
    digits: Boolean = false,
    decimal: Boolean = false,
    mostLetters: Int? = null,
) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Label(label, style = Type.small)
        BasicTextField(
            text,
            Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label },
            inputTransformation = when {
                digits -> DigitsOnly
                decimal -> NumberOnly
                else -> mostLetters?.let(InputTransformation::maxLengthReject)
            },
            textStyle = Type.body,
            keyboardOptions = KeyboardOptions(
                capitalization = if (digits || decimal) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
                keyboardType = when {
                    digits -> KeyboardType.Number
                    decimal -> KeyboardType.Decimal
                    else -> KeyboardType.Text
                },
                imeAction = if (mostLetters == null) ImeAction.Done else ImeAction.Default,
            ),
            lineLimits = if (mostLetters == null) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(2, 4),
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
 * A number between the ends of [range], in steps of [step]. [onChange] comes while a finger moves it,
 * and [onDone] once when it lets go.
 */
@Composable
fun Slider(description: String, value: Int, range: IntRange, step: Int, onChange: (Int) -> Unit, onDone: () -> Unit = {}) {
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)

    /** The round end of the line is also the way from the side to the first value. */
    fun Density.end() = 12.dp.toPx()

    fun PointerInputScope.choose(x: Float) {
        val share = ((x - end()) / (size.width - 2 * end())).coerceIn(0f, 1f)
        change(range.first + (share * (range.last - range.first) / step).roundToInt() * step)
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(TouchTarget)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), range.first.toFloat()..range.last.toFloat())
                setProgress { target ->
                    change(target.roundToInt().coerceIn(range))
                    done()
                    true
                }
            }
            .pointerInput(range, step) {
                detectTapGestures {
                    choose(it.x)
                    done()
                }
            }
            .pointerInput(range, step) {
                detectHorizontalDragGestures(onDragEnd = { done() }, onDragCancel = { done() }) { touch, _ ->
                    touch.consume()
                    choose(touch.position.x)
                }
            },
    ) {
        val x = end() + (size.width - 2 * end()) * (value - range.first) / (range.last - range.first)
        drawLine(Palette.line, Offset(end(), center.y), Offset(size.width - end(), center.y), 4.dp.toPx(), StrokeCap.Round)
        drawLine(Palette.text, Offset(end(), center.y), Offset(x, center.y), 4.dp.toPx(), StrokeCap.Round)
        drawCircle(Palette.text, 10.dp.toPx(), Offset(x, center.y))
    }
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
