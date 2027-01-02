// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.core.Canvas as ProjectCanvas
import io.github.gnsic.salep.core.Gesture
import io.github.gnsic.salep.ui.kit.Palette
import kotlin.math.abs
import kotlin.math.roundToLong

/** Rust measures pictures in 1/256 canvas pixels. */
private const val UNITS = 256f

/** How near the middle or the edge of the canvas a picture has to be to jump to it. */
private val SnapDistance = 8.dp

/** Two fingers often turn a little while they move or pinch. Only from this many degrees on it is meant. */
private const val TWIST_SLOP = 6f

/** Turning jumps to multiples of this, in thousandths of a degree. */
private const val STRAIGHT = 45_000

/**
 * An outline around the selected picture, dark on both sides so that it is visible on any picture. Lines
 * across the canvas show what it has jumped to.
 */
@Composable
fun PictureOutline(model: AppModel, canvas: ProjectCanvas, modifier: Modifier) {
    Canvas(modifier.clipToBounds()) {
        val move = model.shownPicture() ?: return@Canvas
        val scale = size.width / (canvas.width * UNITS)
        val (left, top, width, height) = move.rect.map { it * scale }
        val middle = Offset(left + width / 2, top + height / 2)
        val outline = Path()
        for ((right, down) in listOf(-width to -height, width to -height, width to height, -width to height)) {
            val corner = middle + Offset(right * move.cos - down * move.sin, right * move.sin + down * move.cos) / 2f
            if (outline.isEmpty) outline.moveTo(corner.x, corner.y) else outline.lineTo(corner.x, corner.y)
        }
        outline.close()
        for ((color, wide) in listOf(Palette.window to 4.dp, Palette.text to 2.dp)) drawPath(outline, color, style = Stroke(wide.toPx()))

        fun guide(from: Offset, to: Offset) {
            for ((color, wide) in listOf(Palette.window to 4.dp, Palette.snapped to 2.dp)) drawLine(color, from, to, wide.toPx())
        }
        move.guideX?.let { guide(Offset(it * scale, 0f), Offset(it * scale, size.height)) }
        move.guideY?.let { guide(Offset(0f, it * scale), Offset(size.width, it * scale)) }
    }
}

/**
 * One finger moves the selected picture, and two also change its size and turn it. The canvas is [width]
 * pixels wide on the screen. This only measures what fingers do. Rust says where the picture goes.
 */
suspend fun PointerInputScope.movePicture(
    model: AppModel,
    canvas: ProjectCanvas,
    haptics: HapticFeedback,
    width: () -> Int,
) = awaitEachGesture {
    awaitFirstDown()
    if (width() == 0 || !model.canMovePicture()) return@awaitEachGesture
    val units = canvas.width * UNITS / width()
    var (pan, zoom) = Offset.Zero to 1f
    var twist = 0f
    var isMoving = false
    var isTurning = false
    var snapped: Any? = null
    var isDone = false
    try {
        while (!isDone) {
            val event = awaitPointerEvent()
            // Android takes a touch away by consuming its end.
            if (event.changes.any { it.isConsumed }) break
            pan += event.calculatePan()
            zoom *= event.calculateZoom()
            twist += event.calculateRotation()
            val spread = abs(zoom - 1) * event.calculateCentroidSize(useCurrent = false)
            if (!isTurning && abs(twist) > TWIST_SLOP) {
                isTurning = true
                twist = 0f
            }
            if (!isMoving && (isTurning || maxOf(pan.getDistance(), spread) > viewConfiguration.touchSlop)) {
                isMoving = true
                // Otherwise the picture would jump.
                pan = Offset.Zero
                zoom = 1f
            }
            isDone = event.changes.none { it.pressed }
            if (!isMoving) continue
            event.changes.forEach { it.consume() }
            model.movePicture(
                Gesture(
                    dx = (pan.x * units).roundToLong(),
                    dy = (pan.y * units).roundToLong(),
                    zoom = (zoom * 1_000_000.0).roundToLong(),
                    turn = if (isTurning) (twist * 1_000.0).roundToLong() else 0,
                ),
                threshold = (SnapDistance.toPx() * units).roundToLong(),
            )
            // A short tick for everything that it jumps to, because the finger can hide the lines.
            val now = model.picture?.let { move ->
                Triple(move.guideX, move.guideY, move.placement.angle.takeIf { isTurning && it % STRAIGHT == 0 })
            }
            if (now != snapped && now?.toList()?.any { it != null } == true) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            snapped = now
        }
    } finally {
        if (isDone && isMoving) model.dropPicture() else model.cancelPicture()
    }
}
