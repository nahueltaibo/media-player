package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.VideoItem
import ca.taibo.mediaplayer.ui.design.AppTheme
import coil3.compose.AsyncImage

/**
 * A cover from the artwork store, filling its box, over a quiet [placeholder]. [fallback] shows
 * when [url] is missing or doesn't load, as a video's own frame does for a TMDB poster offline.
 */
@Composable
fun Artwork(
    url: String?,
    modifier: Modifier = Modifier,
    shape: Shape? = null,
    fallback: String? = null,
    placeholder: ImageVector = Icons.Filled.MusicNote,
) {
    val c = AppTheme.colors
    val clipped = if (shape != null) modifier.clip(shape) else modifier
    var failed by remember(url) { mutableStateOf(false) }
    val shown = if (failed) fallback else url ?: fallback
    Box(clipped.background(c.surface2), contentAlignment = Alignment.Center) {
        if (shown == null) {
            Icon(placeholder, contentDescription = null, tint = c.muted)
        } else {
            AsyncImage(
                shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                onError = { if (shown == url) failed = true },
            )
        }
    }
}

/** A video's 16:9 picture: TMDB's backdrop or episode still, else the frame grabbed from the file. */
fun wideArtwork(item: CatalogItem): String? = (item as? VideoItem)?.backdropUrl ?: item.artworkUrl

/** For [ca.taibo.mediaplayer.ui.design.MediaCard]: the cover when there is one, else the card's own placeholder. */
fun artworkOrNull(url: String?): (@Composable () -> Unit)? =
    url?.let { { AsyncImage(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) } }

fun formatTime(ms: Long?): String {
    if (ms == null || ms < 0) return "–:––"
    val total = ms / 1000
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = (total % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$seconds" else "$minutes:$seconds"
}
