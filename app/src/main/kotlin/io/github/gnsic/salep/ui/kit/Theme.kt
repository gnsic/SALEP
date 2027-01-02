// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui.kit

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * The greys are neutral, because a tint around a picture changes how its colours look.
 * Colour is only used when it means something.
 */
object Palette {
    /** Also in `styles.xml`, for the moment before the first screen is drawn. */
    val window = Color(0xFF121212)
    val panel = Color(0xFF1E1E1E)
    val control = Color(0xFF303030)
    val line = Color(0xFF757575)
    val dim = Color(0xFFB0B0B0)
    val text = Color(0xFFEDEDED)
    val danger = Color(0xFFFF9A8C)

    /** A line that a picture has jumped to. */
    val snapped = Color(0xFF4DD0E1)

    /** What an empty part of the video looks like. */
    val picture = Color.Black
}

object Type {
    // Digits of equal width keep numbers from jumping when they change.
    private val base = TextStyle(color = Palette.text, fontFeatureSettings = "tnum")
    val title = base.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium)
    val body = base.copy(fontSize = 16.sp, lineHeight = 22.sp)
    val small = base.copy(fontSize = 14.sp, lineHeight = 20.sp, color = Palette.dim)
    val tiny = base.copy(fontSize = 12.sp, lineHeight = 16.sp, color = Palette.dim)
}

/** The smallest side of anything that can be touched. */
val TouchTarget = 48.dp

/** Must be around every screen. It makes everything clickable react to touch and focus. */
@Composable
fun Theme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalIndication provides Highlight, content = content)
}

private data object Highlight : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = HighlightNode(interactionSource)
}

private class HighlightNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
    private var presses = 0
    private var focuses = 0

    override fun onAttach() {
        presses = 0
        focuses = 0
        coroutineScope.launch {
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> presses++
                    is PressInteraction.Release, is PressInteraction.Cancel -> presses--
                    is FocusInteraction.Focus -> focuses++
                    is FocusInteraction.Unfocus -> focuses--
                }
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (presses > 0 || focuses > 0) drawRect(Color.White, alpha = 0.16f)
    }
}
