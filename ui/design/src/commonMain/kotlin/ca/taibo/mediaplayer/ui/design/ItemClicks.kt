package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset

/** How a click picks an item while selecting: on its own, or everything from the last pick to it. */
enum class SelectGesture { Toggle, Range }

/**
 * A tap opens or plays; a right-click on a desktop opens the item's menu. [onMenu] gets where a
 * right-click landed, as an offset for the menu, or null for a long press.
 *
 * With [onSelect], items can be selected as in a file manager: a long press, Ctrl+click or
 * Shift+click picks, and while [selecting] a plain tap picks too. Without it a long press opens
 * the menu. With a remote or keyboard, the menu key opens the menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.itemClicks(
    onClick: () -> Unit,
    onMenu: (DpOffset?) -> Unit,
    onSelect: ((SelectGesture) -> Unit)? = null,
    selecting: Boolean = false,
): Modifier {
    val density = LocalDensity.current
    val menu by rememberUpdatedState(onMenu)
    // The keys held when the button went down; the click reads them when it lands.
    val held = remember { HeldKeys() }
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                // Before the click below sees it, so a right-click never also opens the item.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press) continue
                val keys = event.keyboardModifiers
                held.gesture = when {
                    keys.isShiftPressed -> SelectGesture.Range
                    keys.isCtrlPressed || keys.isMetaPressed -> SelectGesture.Toggle
                    else -> null
                }
                if (event.buttons.isSecondaryPressed) {
                    val at = event.changes.first().position
                    // A menu opens below its anchor: from there, back up to the pointer.
                    with(density) { menu(DpOffset(at.x.toDp(), (at.y - size.height).toDp())) }
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }.onKeyEvent {
        // A TV remote's or keyboard's menu key opens the menu.
        if (it.key != Key.Menu || it.type != KeyEventType.KeyUp) return@onKeyEvent it.key == Key.Menu
        menu(null)
        true
    }.combinedClickable(
        onClick = {
            val gesture = held.gesture
            held.gesture = null
            when {
                onSelect != null && gesture != null -> onSelect(gesture)
                onSelect != null && selecting -> onSelect(SelectGesture.Toggle)
                else -> onClick()
            }
        },
        onLongClick = { if (onSelect != null) onSelect(SelectGesture.Toggle) else onMenu(null) },
    )
}

private class HeldKeys {
    var gesture: SelectGesture? = null
}
