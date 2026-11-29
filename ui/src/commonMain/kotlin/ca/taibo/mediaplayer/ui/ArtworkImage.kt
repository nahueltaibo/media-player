package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import ca.taibo.mediaplayer.app.ArtworkRef
import ca.taibo.mediaplayer.app.ArtworkService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decodes an encoded image, scaled down so neither side passes [maxPx]. Null if it isn't an image. */
internal expect fun decodeArtwork(bytes: ByteArray, maxPx: Int): ImageBitmap?

val LocalArtwork = staticCompositionLocalOf<ArtworkService?> { null }

/** Lets every [Artwork] below load images. Without it they show placeholders. */
@Composable
fun ProvideArtwork(service: ArtworkService, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalArtwork provides service, content = content)

/** The image for [art] filling its parent, or [icon] while it loads and when there is none. */
@Composable
fun ArtworkContent(art: ArtworkRef?, icon: ImageVector, iconSize: Dp, imageSize: Dp) {
    val px = with(LocalDensity.current) { imageSize.roundToPx() }
    val image = rememberArtwork(art, px)
    if (image != null) {
        Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    } else {
        Icon(icon, null, Modifier.size(iconSize), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun rememberArtwork(art: ArtworkRef?, sizePx: Int): ImageBitmap? {
    val service = LocalArtwork.current
    // Fixed steps let rows of different sizes share decoded bitmaps.
    val bucket = BUCKETS.firstOrNull { it >= sizePx } ?: BUCKETS.last()
    val memoryKey = art?.let { it to bucket }
    val image by produceState(memoryKey?.let(DecodedArtwork::get), memoryKey, service) {
        if (value != null || art == null || service == null) return@produceState
        value = withContext(Dispatchers.Default) {
            service.load(art)?.let { decodeArtwork(it, bucket) }
        }?.also { DecodedArtwork.put(memoryKey!!, it) }
    }
    return image
}

private val BUCKETS = listOf(128, 256, 512, 1024)

/** Recently shown bitmaps, so scrolling back doesn't flash the placeholder. Only touched on the UI thread. */
private object DecodedArtwork {
    private const val MAX = 150
    private val map = LinkedHashMap<Pair<ArtworkRef, Int>, ImageBitmap>()

    fun get(key: Pair<ArtworkRef, Int>): ImageBitmap? = map.remove(key)?.also { map[key] = it }

    fun put(key: Pair<ArtworkRef, Int>, image: ImageBitmap) {
        map[key] = image
        while (map.size > MAX) map.remove(map.keys.first())
    }
}
