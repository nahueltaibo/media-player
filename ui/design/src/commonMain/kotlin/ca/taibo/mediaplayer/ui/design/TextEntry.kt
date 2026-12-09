package ca.taibo.mediaplayer.ui.design

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager

/**
 * Whether a text field has the keyboard. Window-wide shortcuts such as Space for play and pause
 * check it, so they can act even when a clicked button kept focus, yet never eat typing.
 */
object TextEntry {
    // Only the UI thread reads or writes it.
    private var owner: Any? = null

    val active: Boolean get() = owner != null

    internal fun focus(token: Any, focused: Boolean) {
        if (focused) owner = token else if (owner === token) owner = null
    }
}

/**
 * Marks a text field so [TextEntry.active] is true while it has focus.
 *
 * Up and down leave a [singleLine] field for what's above or below it. A text field keeps every
 * arrow key for its cursor otherwise, and a TV remote, which has only arrows, could never get out.
 */
fun Modifier.textEntry(singleLine: Boolean = true): Modifier = composed {
    val token = remember { Any() }
    val focus = LocalFocusManager.current
    DisposableEffect(token) { onDispose { TextEntry.focus(token, false) } }
    onFocusChanged { TextEntry.focus(token, it.isFocused) }.onPreviewKeyEvent {
        val direction = when (it.key) {
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionDown -> FocusDirection.Down
            else -> null
        }
        if (!singleLine || direction == null) return@onPreviewKeyEvent false
        if (it.type == KeyEventType.KeyDown) focus.moveFocus(direction)
        true
    }
}
