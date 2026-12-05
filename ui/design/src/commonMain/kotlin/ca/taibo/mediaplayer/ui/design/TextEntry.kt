package ca.taibo.mediaplayer.ui.design

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged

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

/** Marks a text field so [TextEntry.active] is true while it has focus. */
fun Modifier.textEntry(): Modifier = composed {
    val token = remember { Any() }
    DisposableEffect(token) { onDispose { TextEntry.focus(token, false) } }
    onFocusChanged { TextEntry.focus(token, it.isFocused) }
}
