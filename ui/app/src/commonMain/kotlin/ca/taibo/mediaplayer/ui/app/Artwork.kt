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
import coil3.Uri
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
                imageModel(shown), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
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

/**
 * What to hand Coil for [url]. A stored cover is a `file:` URI, and on Windows that reads
 * `file:/C:/Users/...`: Coil's own parser takes the drive letter's colon for the end of a scheme
 * ("file:/C"), finds no fetcher, and the cover never shows. So a `file:` URI goes in as a [Uri]
 * built from its parts, whose path Coil turns into a native one; any other url goes in as it is.
 */
internal fun imageModel(url: String): Any = fileUri(url)?.let { Uri(scheme = "file", path = it) } ?: url

/** [separator] given: the same, with that path separator, so a test can stand in for Windows. */
internal fun imageModel(url: String, separator: String): Any =
    fileUri(url)?.let { Uri(scheme = "file", path = it, separator = separator) } ?: url

/**
 * The decoded path of a `file:` URI, with any authority ("file:///x", "file://localhost/x") dropped,
 * or null when [url] is not one. "file:/C:/a%20b.img" gives "/C:/a b.img".
 */
internal fun fileUri(url: String): String? {
    if (!url.startsWith("file:", ignoreCase = true)) return null
    var rest = url.substring(5)
    if (rest.startsWith("//")) rest = rest.substring(2).let { r -> r.indexOf('/').let { if (it < 0) "" else r.substring(it) } }
    rest = rest.substringBefore('?').substringBefore('#')
    return percentDecode(rest).ifEmpty { null }
}

// %XX escapes as UTF-8 bytes; a stray '%' stays as it is.
private fun percentDecode(s: String): String {
    if ('%' !in s) return s
    val out = mutableListOf<Byte>()
    var i = 0
    while (i < s.length) {
        val hex = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
        if (hex != null) {
            out += hex.toByte()
            i += 3
        } else {
            val next = s.indexOf('%', i + 1).let { if (it < 0) s.length else it }
            out += s.substring(i, next).encodeToByteArray().asList()
            i = next
        }
    }
    return out.toByteArray().decodeToString()
}

/** A video's 16:9 picture: TMDB's backdrop or episode still, else the frame grabbed from the file. */
fun wideArtwork(item: CatalogItem): String? = (item as? VideoItem)?.backdropUrl ?: item.artworkUrl

/** For [ca.taibo.mediaplayer.ui.design.MediaCard]: the cover when there is one, else the card's own placeholder. */
fun artworkOrNull(url: String?): (@Composable () -> Unit)? =
    url?.let { { AsyncImage(imageModel(it), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) } }

fun formatTime(ms: Long?): String {
    if (ms == null || ms < 0) return "–:––"
    val total = ms / 1000
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = (total % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')}:$seconds" else "$minutes:$seconds"
}
