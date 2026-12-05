package ca.taibo.mediaplayer.ui.design

import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable

/**
 * Switch colours that show an off switch clearly: the default draws its thumb and border in the
 * divider colour, which nearly disappears on the settings surface.
 */
@Composable
fun appSwitchColors(): SwitchColors {
    val c = AppTheme.colors
    return SwitchDefaults.colors(
        checkedThumbColor = c.onAccent,
        checkedTrackColor = c.accent,
        uncheckedThumbColor = c.muted,
        uncheckedTrackColor = c.surface2,
        uncheckedBorderColor = c.muted,
    )
}
