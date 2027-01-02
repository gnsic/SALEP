// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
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

/** An outline around the selected picture, dark on both sides so that it is visible on any picture. */
@Composable
fun PictureOutline(model: AppModel, canvas: ProjectCanvas, modifier: Modifier) {
    Canvas(modifier.clipToBounds()) {
        val rect = model.shownPicture()?.rect ?: return@Canvas
        val scale = size.width / (canvas.width * UNITS)
        val corner = Offset(rect[0] * scale, rect[1] * scale)
        val shape = Size(rect[2] * scale, rect[3] * scale)
        drawRect(Palette.window, corner, shape, style = Stroke(4.dp.toPx()))
        drawRect(Palette.text, corner, shape, style = Stroke(2.dp.toPx()))
    }
}

/**
 * One finger moves the selected picture, and two also change its size. The canvas is [width] pixels
 * wide on the screen. This only measures what fingers do. Rust says where the picture goes.
 */
suspend fun PointerInputScope.movePicture(model: AppModel, canvas: ProjectCanvas, width: () -> Int) = awaitEachGesture {
    awaitFirstDown()
    if (width() == 0 || !model.canMovePicture()) return@awaitEachGesture
    val units = canvas.width * UNITS / width()
    var (pan, zoom) = Offset.Zero to 1f
    var isMoving = false
    var isDone = false
    try {
        while (!isDone) {
            val event = awaitPointerEvent()
            // Android takes a touch away by consuming its end.
            if (event.changes.any { it.isConsumed }) break
            pan += event.calculatePan()
            zoom *= event.calculateZoom()
            val spread = abs(zoom - 1) * event.calculateCentroidSize(useCurrent = false)
            if (!isMoving && maxOf(pan.getDistance(), spread) > viewConfiguration.touchSlop) {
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
                ),
                threshold = (SnapDistance.toPx() * units).roundToLong(),
            )
        }
    } finally {
        if (isDone && isMoving) model.dropPicture() else model.cancelPicture()
    }
}
