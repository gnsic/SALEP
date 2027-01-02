// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Curve
import io.github.gnsic.salep.core.Part
import io.github.gnsic.salep.core.Property
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Choice
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.Field
import io.github.gnsic.salep.ui.kit.IconButton
import io.github.gnsic.salep.ui.kit.Icons
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.Stepper
import io.github.gnsic.salep.ui.kit.TouchTarget
import io.github.gnsic.salep.ui.kit.Type

/** The ways from one key to the next that the app offers. The project keeps only their numbers. */
private val Curves = listOf(
    R.string.curve_steady to Curve.Linear,
    R.string.curve_speed_up to Curve.Bezier(420, 0, 1_000, 1_000),
    R.string.curve_slow_down to Curve.Bezier(0, 0, 580, 1_000),
    R.string.curve_smooth to Curve.Bezier(420, 0, 580, 1_000),
    R.string.curve_overshoot to Curve.Bezier(340, 1_560, 640, 1_000),
    R.string.curve_jump to Curve.Hold,
)

/** One step of a button, in hundredths. */
private val Steps = listOf(10, 100, 1_000)

@get:StringRes
private val Property.label: Int
    get() = when (this) {
        Property.POSITION -> R.string.position
        Property.SCALE -> R.string.size
        Property.ANGLE -> R.string.rotation
    }

@get:StringRes
private val Part.label: Int
    get() = when (this) {
        Part.X -> R.string.part_x
        Part.Y -> R.string.part_y
        Part.SCALE -> R.string.part_size
        Part.ANGLE -> R.string.part_angle
    }

@get:StringRes
private val Part.unit: Int
    get() = when (this) {
        Part.X, Part.Y -> R.string.value_pixels
        Part.SCALE -> R.string.value_percent
        Part.ANGLE -> R.string.value_degrees
    }

/**
 * Where the selected picture is, how large it is and how far it is turned, in exact numbers, and their
 * keys at the playhead. It takes the place of the tools, so that the preview and the timeline stay
 * visible. Every property looks equally high, so that nothing moves away under a finger.
 */
@Composable
fun TransformPanel(model: AppModel, onClose: () -> Unit) {
    var property by rememberSaveable { mutableStateOf(Property.POSITION) }
    var step by rememberSaveable { mutableIntStateOf(100) }
    var typing: Part? by rememberSaveable { mutableStateOf(null) }
    var isChoosingCurve by rememberSaveable { mutableStateOf(false) }
    val picture = model.shownPicture()
    val keys = model.keyInfo(property)

    Column(
        Modifier.fillMaxWidth().background(Palette.panel).verticalScroll(rememberScrollState()).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (choice in Property.entries) {
                    Choice(choice == property, { property = choice }) {
                        Label(stringResource(choice.label), style = Type.small.copy(color = Palette.text), maxLines = 1)
                    }
                }
            }
            IconButton(Icons.PreviousKey, stringResource(R.string.previous_key), { keys?.previous?.let(model::seek) }, keys?.previous != null)
            if (keys?.isKey == true) {
                IconButton(Icons.DeleteKey, stringResource(R.string.delete_key), { model.toggleKey(property) })
            } else {
                IconButton(Icons.AddKey, stringResource(R.string.add_key), { model.toggleKey(property) }, keys != null)
            }
            IconButton(Icons.NextKey, stringResource(R.string.next_key), { keys?.next?.let(model::seek) }, keys?.next != null)
        }
        for (part in Part.entries.filter { it.property == property }) {
            val name = stringResource(part.label)
            Stepper(
                name,
                picture?.let { stringResource(part.unit, numberText(it.shown(part))) } ?: "–",
                less = stringResource(R.string.less, name),
                more = stringResource(R.string.more, name),
                onSteps = { model.adjustPicture(part, it * step, isStep = true) },
                onDone = model::dropPicture,
                onType = { typing = part },
                enabled = picture != null,
            )
        }
        if (property != Property.POSITION) {
            Box(Modifier.fillMaxWidth().height(TouchTarget), contentAlignment = Alignment.Center) {
                if (picture != null && property == Property.SCALE) {
                    Label(stringResource(R.string.picture_size, numberText(picture.width), numberText(picture.height)), style = Type.small)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(stringResource(R.string.step), style = Type.small)
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (choice in Steps) {
                        Choice(choice == step, { step = choice }) { Label(numberText(choice.toLong())) }
                    }
                }
                keys?.curve?.let { curve ->
                    // Its name would not fit, but its shape does.
                    IconButton(rememberCurveIcon(curve), stringResource(R.string.curve, curveName(curve)), { isChoosingCurve = true })
                }
            }
            Button(stringResource(R.string.close), onClose)
        }
    }

    val typed = typing
    if (typed != null && picture != null) NumberDialog(model, typed, picture.shown(typed)) { typing = null }
    val curve = keys?.curve
    if (isChoosingCurve && curve != null) CurveDialog(model, property, curve) { isChoosingCurve = false }
}

@Composable
private fun curveName(curve: Curve): String =
    stringResource(Curves.firstOrNull { it.second == curve }?.first ?: R.string.curve_other)

@Composable
private fun NumberDialog(model: AppModel, part: Part, now: Long, onDismiss: () -> Unit) {
    val text = rememberTextFieldState(numberText(now))
    val number = readNumber(text.text.toString())
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focus.requestFocus()
        text.edit { selectAll() }
    }
    Dialog(
        stringResource(part.property.label),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(
                stringResource(R.string.set),
                {
                    if (number != null) {
                        model.adjustPicture(part, number, isStep = false)
                        model.dropPicture()
                    }
                    onDismiss()
                },
                kind = ButtonKind.Main,
                enabled = number != null,
            )
        },
    ) {
        if (part.property == Property.POSITION) Label(stringResource(R.string.position_explanation), style = Type.small)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
            Field(stringResource(part.label), text, Modifier.weight(1f).focusRequester(focus), decimal = true)
            // Some keyboards have no minus for numbers.
            if (part != Part.SCALE) {
                Button(stringResource(R.string.change_sign), { if (number != null) text.setTextAndPlaceCursorAtEnd(numberText(-number)) })
            }
        }
    }
}

@Composable
private fun CurveDialog(model: AppModel, property: Property, now: Curve, onDismiss: () -> Unit) {
    Dialog(
        stringResource(R.string.curve_title),
        onDismiss,
        actions = {
            Button(
                stringResource(R.string.delete_all_keys),
                {
                    model.clearKeys(property)
                    onDismiss()
                },
                kind = ButtonKind.Danger,
            )
            Button(stringResource(R.string.cancel), onDismiss)
        },
    ) {
        FlowRow(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((label, curve) in Curves) {
                Choice(
                    curve == now,
                    {
                        model.setCurve(property, curve)
                        onDismiss()
                    },
                ) {
                    Image(rememberCurveIcon(curve), null, Modifier.size(48.dp), colorFilter = ColorFilter.tint(Palette.text))
                    Label(stringResource(label), style = Type.small)
                }
            }
        }
    }
}

/** Time goes to the right, and the value goes up. */
@Composable
private fun rememberCurveIcon(curve: Curve): ImageVector = remember(curve) {
    Icons.drawn("Curve") {
        moveTo(4f, 20f)
        when (curve) {
            Curve.Linear -> lineTo(20f, 6f)
            Curve.Hold -> {
                lineTo(20f, 20f)
                lineTo(20f, 6f)
            }
            is Curve.Bezier -> curveTo(
                4 + curve.x1 * 0.016f, 20 - curve.y1 * 0.014f, 4 + curve.x2 * 0.016f, 20 - curve.y2 * 0.014f, 20f, 6f,
            )
        }
    }
}
