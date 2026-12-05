package ca.taibo.mediaplayer.ui.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * How much room the window gives, in Material's width classes. Phones are [Compact]; tablets
 * and narrow desktop windows [Medium]; landscape tablets and desktop windows [Expanded].
 */
enum class WindowClass(
    /** Horizontal padding of screen content and shelves. */
    val gutter: Dp,
    /** How much bigger shelf cards are than on a phone, so a wide window shows art, not gaps. */
    val cardScale: Float,
) {
    Compact(16.dp, 1f),
    Medium(24.dp, 1.12f),
    Expanded(32.dp, 1.25f),
    ;

    val wide: Boolean get() = this != Compact

    companion object {
        fun of(width: Dp): WindowClass = when {
            width < 600.dp -> Compact
            width < 1024.dp -> Medium
            else -> Expanded
        }
    }
}

internal val LocalWindowClass = staticCompositionLocalOf { WindowClass.Compact }

/** Sets the window class for [content], from the app shell's measured width. */
@Composable
fun ProvideWindowClass(window: WindowClass, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalWindowClass provides window, content = content)
}

/** A card's width in the current window. */
val CardStyle.scaledWidth: Dp
    @Composable @ReadOnlyComposable get() = width * LocalWindowClass.current.cardScale
