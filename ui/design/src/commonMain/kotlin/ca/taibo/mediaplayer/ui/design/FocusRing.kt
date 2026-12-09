package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.ripple
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Every plain `clickable` in the app: Material's ripple, plus an accent ring while the item has
 * focus. A TV remote, or a keyboard's Tab and arrows, moves focus; without the ring nobody can
 * see where it is. A tap never focuses an item, so touch and mouse never show it.
 */
internal class FocusRingIndication(private val color: Color) : IndicationNodeFactory {
    private val ripple = ripple()

    override fun create(interactionSource: InteractionSource): DelegatableNode =
        FocusRingNode(ripple.create(interactionSource), interactionSource, color)

    override fun equals(other: Any?) = other is FocusRingIndication && other.color == color

    override fun hashCode() = color.hashCode()
}

private class FocusRingNode(
    ripple: DelegatableNode,
    private val source: InteractionSource,
    private val color: Color,
) : DelegatingNode(), DrawModifierNode {
    private var focused = 0

    init {
        delegate(ripple)
    }

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collect {
                when (it) {
                    is FocusInteraction.Focus -> focused++
                    is FocusInteraction.Unfocus -> focused--
                    else -> return@collect
                }
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (focused <= 0) return
        val width = RING_WIDTH.toPx()
        val inset = width / 2
        drawRoundRect(
            color = color,
            topLeft = Offset(inset, inset),
            size = Size(size.width - width, size.height - width),
            cornerRadius = CornerRadius(RING_RADIUS.toPx()),
            style = Stroke(width),
        )
    }
}

/**
 * Material's own buttons draw focus as a faint state layer, too faint to find from a sofa; this
 * makes it plain. Press, hover and drag stay as Material has them.
 */
internal val StrongFocusRipple = RippleConfiguration(
    rippleAlpha = RippleAlpha(draggedAlpha = 0.16f, focusedAlpha = 0.3f, hoveredAlpha = 0.08f, pressedAlpha = 0.1f),
)

private val RING_WIDTH = 3.dp
private val RING_RADIUS = 8.dp

/**
 * A ring around a Material button while it has focus. Their own focus layer barely shows on a
 * filled accent button, so every Button and OutlinedButton in the app wears this.
 */
fun Modifier.focusRing(): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val color = AppTheme.colors.text
    onFocusChanged { focused = it.hasFocus }.drawWithContent {
        drawContent()
        if (!focused) return@drawWithContent
        val gap = BUTTON_RING_GAP.toPx()
        val width = RING_WIDTH.toPx()
        val out = gap + width / 2
        drawRoundRect(
            color = color,
            topLeft = Offset(-out, -out),
            size = Size(size.width + 2 * out, size.height + 2 * out),
            cornerRadius = CornerRadius(size.height / 2 + out),
            style = Stroke(width),
        )
    }
}

private val BUTTON_RING_GAP = 2.dp
