package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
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
 * A TMDB image is asked for at a size that fills the box sharply, as a hero on a big screen needs.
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
    BoxWithConstraints(clipped.background(c.surface2), contentAlignment = Alignment.Center) {
        val widthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else null
        val sized = url?.let { u -> widthPx?.let { tmdbSized(u, it) } }
        // The sharper copy first; if it doesn't load, the stored one, then the fallback.
        val tries = remember(url, sized, fallback) { listOfNotNull(sized, url, fallback).distinct() }
        var attempt by remember(tries) { mutableStateOf(0) }
        val shown = tries.getOrNull(attempt)
        if (shown == null) {
            Icon(placeholder, contentDescription = null, tint = c.muted)
        } else {
            AsyncImage(
                shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                onError = { attempt++ },
            )
        }
    }
}

/**
 * [url] at the smallest TMDB size at least [widthPx] wide, among those TMDB serves for the kind of
 * image the stored size names: backdrops are stored at w780, stills at w300 and posters at w342.
 * Never smaller than stored; other urls come back unchanged.
 */
internal fun tmdbSized(url: String, widthPx: Int): String {
    val m = TMDB_IMAGE.matchEntire(url) ?: return url
    val stored = m.groupValues[2]
    val sizes = TMDB_SIZES[stored] ?: return url
    val pick = sizes.firstOrNull { it.removePrefix("w").toInt() >= widthPx } ?: "original"
    return if (pick == stored) url else m.groupValues[1] + pick + "/" + m.groupValues[3]
}

private val TMDB_IMAGE = Regex("(https://image\\.tmdb\\.org/t/p/)(w\\d+)/([^/]+)")

// TMDB's sizes for each kind of image, from its configuration, from the size this app stores up.
private val TMDB_SIZES = mapOf(
    "w780" to listOf("w780", "w1280"),
    "w300" to listOf("w300"),
    "w342" to listOf("w342", "w500", "w780"),
)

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
