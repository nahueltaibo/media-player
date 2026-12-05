package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset

/**
 * A tap opens or plays; a long press, or a right-click on a desktop, opens the item's menu.
 * [onMenu] gets where a right-click landed, as an offset for the menu, or null for a long press.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.itemClicks(onClick: () -> Unit, onMenu: (DpOffset?) -> Unit): Modifier {
    val density = LocalDensity.current
    val menu by rememberUpdatedState(onMenu)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    val at = event.changes.first().position
                    // A menu opens below its anchor: from there, back up to the pointer.
                    with(density) { menu(DpOffset(at.x.toDp(), (at.y - size.height).toDp())) }
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }.combinedClickable(onClick = onClick, onLongClick = { onMenu(null) })
}

