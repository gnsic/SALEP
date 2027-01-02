// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui.kit

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Line icons on a 24 by 24 grid. [IconButton] gives them their colour. */
object Icons {
    val Back = icon("Back", mirrored = true) {
        moveTo(20f, 12f)
        horizontalLineTo(4f)
        moveTo(11f, 5f)
        lineTo(4f, 12f)
        lineTo(11f, 19f)
    }
    val More = icon("More", width = 3.5f) {
        for (y in listOf(5f, 12f, 19f)) {
            moveTo(12f, y)
            horizontalLineToRelative(0.01f)
        }
    }
    val PreviousFrame = icon("PreviousFrame", mirrored = true) {
        moveTo(6f, 5f)
        verticalLineTo(19f)
        moveTo(18f, 5f)
        lineTo(10f, 12f)
        lineTo(18f, 19f)
    }
    val NextFrame = icon("NextFrame", mirrored = true) {
        moveTo(18f, 5f)
        verticalLineTo(19f)
        moveTo(6f, 5f)
        lineTo(14f, 12f)
        lineTo(6f, 19f)
    }
    val Play = icon("Play") {
        moveTo(8f, 5f)
        lineTo(19f, 12f)
        lineTo(8f, 19f)
        close()
    }
    val Pause = icon("Pause", width = 3f) {
        for (x in listOf(8f, 16f)) {
            moveTo(x, 6f)
            verticalLineTo(18f)
        }
    }
    val Undo = icon("Undo") {
        moveTo(9f, 5f)
        lineTo(4f, 10f)
        lineTo(9f, 15f)
        moveTo(4f, 10f)
        horizontalLineTo(15f)
        arcToRelative(5f, 5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 0f, 10f)
        horizontalLineTo(11f)
    }
    val Redo = icon("Redo") {
        moveTo(15f, 5f)
        lineTo(20f, 10f)
        lineTo(15f, 15f)
        moveTo(20f, 10f)
        horizontalLineTo(9f)
        arcToRelative(5f, 5f, 0f, isMoreThanHalf = false, isPositiveArc = false, 0f, 10f)
        horizontalLineTo(13f)
    }

    val Up = icon("Up") {
        moveTo(5f, 15f)
        lineTo(12f, 8f)
        lineTo(19f, 15f)
    }
    val Down = icon("Down") {
        moveTo(5f, 9f)
        lineTo(12f, 16f)
        lineTo(19f, 9f)
    }
    val Delete = icon("Delete") {
        moveTo(4f, 7f)
        horizontalLineTo(20f)
        moveTo(9f, 7f)
        verticalLineTo(4f)
        horizontalLineTo(15f)
        verticalLineTo(7f)
        moveTo(6f, 7f)
        lineTo(7f, 20f)
        horizontalLineTo(17f)
        lineTo(18f, 7f)
    }
    val Image = icon("Image") {
        moveTo(4f, 5f)
        horizontalLineTo(20f)
        verticalLineTo(19f)
        horizontalLineTo(4f)
        close()
        moveTo(4f, 17f)
        lineTo(10f, 11f)
        lineTo(17f, 19f)
        moveTo(15f, 9.5f)
        horizontalLineToRelative(0.01f)
    }
    val Sound = icon("Sound") {
        moveTo(9f, 17f)
        verticalLineTo(5f)
        lineTo(19f, 4f)
        verticalLineTo(15f)
        for (x in listOf(9f, 19f)) {
            val y = if (x == 9f) 17f else 15f
            moveTo(x, y)
            arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, -5f, 0f)
            arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 5f, 0f)
        }
    }
    val Text = icon("Text") {
        moveTo(5f, 8f)
        verticalLineTo(5f)
        horizontalLineTo(19f)
        verticalLineTo(8f)
        moveTo(12f, 5f)
        verticalLineTo(19f)
        moveTo(9f, 19f)
        horizontalLineTo(15f)
    }

    val PreviousKey = icon("PreviousKey", mirrored = true) {
        moveTo(15f, 5f)
        lineTo(8f, 12f)
        lineTo(15f, 19f)
    }
    val NextKey = icon("NextKey", mirrored = true) {
        moveTo(9f, 5f)
        lineTo(16f, 12f)
        lineTo(9f, 19f)
    }

    /** An empty diamond is a place for a key, and a full one is a key. */
    val AddKey = icon("AddKey") { diamond() }
    val DeleteKey = icon("DeleteKey", isFull = true) { diamond() }

    /** An icon that depends on something, with the same lines as all others. */
    fun drawn(name: String, lines: PathBuilder.() -> Unit): ImageVector = icon(name, lines = lines)

    private fun PathBuilder.diamond() {
        moveTo(12f, 4f)
        lineTo(20f, 12f)
        lineTo(12f, 20f)
        lineTo(4f, 12f)
        close()
    }

    private fun icon(
        name: String,
        mirrored: Boolean = false,
        width: Float = 2f,
        isFull: Boolean = false,
        lines: PathBuilder.() -> Unit,
    ): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = mirrored)
            .path(
                fill = if (isFull) SolidColor(Color.White) else null,
                stroke = SolidColor(Color.White),
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = lines,
            )
            .build()
}
