package ca.taibo.mediaplayer.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.QueueEntry
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Turns tracks into playable queue items and remembers which entry each item is. The app and
 * Android Auto both queue through it, so the phone's queue shows what the car started.
 * [resolve] may block, so call [items] off the main thread; [available] never blocks.
 */
class QueueItems(
    private val resolve: (Playable) -> String?,
    private val artwork: (String?) -> Uri? = { it?.let(Uri::parse) },
    private val available: (Track) -> Boolean = { true },
) {
    private val entries = ConcurrentHashMap<String, QueueEntry>()
    private val nextKey = AtomicLong(1)

    /**
     * With [lazy], tracks resolve through [resolver] only as the player loads them, so one slow
     * torrent holds up one track, not the whole queue a car is waiting for.
     */
    fun items(tracks: List<Track>, lazy: Boolean = false): List<MediaItem> = tracks.mapNotNull { track ->
        val key = nextKey.getAndIncrement()
        val uri = if (lazy) "$LAZY_SCHEME:$key".takeIf { available(track) } else resolve(track)
        uri ?: return@mapNotNull null
        val entry = QueueEntry(key, track)
        entries[entry.key.toString()] = entry
        MediaItem.Builder()
            .setMediaId(entry.key.toString())
            .setUri(uri)
            .setMediaMetadata(metadata(track).setIsPlayable(true).setIsBrowsable(false).build())
            .build()
    }

    /** Turns a lazy item's address into the track's own when the player opens it. */
    val resolver = ResolvingDataSource.Resolver { spec: DataSpec ->
        if (spec.uri.scheme != LAZY_SCHEME) return@Resolver spec
        val item = entries[spec.uri.schemeSpecificPart]?.item ?: throw IOException("That queue item is gone.")
        val uri = resolve(item) ?: throw IOException("${item.title} can't play now.")
        spec.withUri(Uri.parse(uri))
    }

    fun entry(mediaId: String): QueueEntry? = entries[mediaId]

    fun forget(mediaId: String) {
        entries.remove(mediaId)
    }

    fun clear() = entries.clear()

    /** Resolves [item] again, such as after its stream moved. Blocks like [items]. */
    fun uri(item: Playable): String? = resolve(item)

    fun metadata(track: Track): MediaMetadata.Builder = MediaMetadata.Builder()
        .setTitle(track.title)
        .setArtist(track.artistName)
        .setAlbumTitle(track.albumTitle)
        .setArtworkUri(artwork(track.artworkUrl))
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

    fun artworkUri(url: String?): Uri? = artwork(url)

    private companion object {
        const val LAZY_SCHEME = "mediaplayer-queue"
    }
}
