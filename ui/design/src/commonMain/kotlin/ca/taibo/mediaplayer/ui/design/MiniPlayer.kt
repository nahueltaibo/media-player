package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What the mini player shows. [progress] is 0..1, or null while the length isn't known. */
@Immutable
data class MiniPlayerState(
    val title: String,
    val subtitle: String?,
    val playing: Boolean,
    val progress: Float?,
)

/**
 * The bar above the tabs while something plays. Tapping it opens the full player; the button
 * plays or pauses without leaving the screen.
 */
@Composable
fun MiniPlayer(
    state: MiniPlayerState,
    onOpen: () -> Unit,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    artwork: (@Composable () -> Unit)? = null,
) {
    val c = AppTheme.colors
    Column(
        modifier.fillMaxWidth().padding(horizontal = Space.s).clip(RoundedCornerShape(10.dp))
            .background(c.surface2).clickable(onClick = onOpen),
    ) {
        Row(Modifier.padding(Space.s), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(c.line), contentAlignment = Alignment.Center) {
                artwork?.invoke()
            }
            Column(Modifier.weight(1f).padding(horizontal = Space.m)) {
                Text(state.title, style = AppTheme.type.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (state.subtitle != null) {
                    Text(state.subtitle, style = AppTheme.type.caption, color = c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = onPlayPause) {
                Icon(
                    if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (state.playing) "Pause" else "Play",
                    tint = c.text,
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.line)) {
            val progress = state.progress
            if (progress != null) {
                Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight().background(c.accent))
            }
        }
    }
}
