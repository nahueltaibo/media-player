package ca.taibo.mediaplayer.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.QueueEntry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Turns tracks into playable queue items and remembers which entry each item is. The app and
 * Android Auto both queue through it, so the phone's queue shows what the car started.
 * [resolve] finds a URI for a track and may block, so call [items] off the main thread.
 */
class QueueItems(private val resolve: (Track) -> String?, private val artwork: (String?) -> Uri? = { it?.let(Uri::parse) }) {
    private val entries = ConcurrentHashMap<String, QueueEntry>()
    private val nextKey = AtomicLong(1)

    fun items(tracks: List<Track>): List<MediaItem> = tracks.mapNotNull { track ->
        val uri = resolve(track) ?: return@mapNotNull null
        val entry = QueueEntry(nextKey.getAndIncrement(), track)
        entries[entry.key.toString()] = entry
        MediaItem.Builder()
            .setMediaId(entry.key.toString())
            .setUri(uri)
            .setMediaMetadata(metadata(track).setIsPlayable(true).setIsBrowsable(false).build())
            .build()
    }

    fun entry(mediaId: String): QueueEntry? = entries[mediaId]

    fun forget(mediaId: String) {
        entries.remove(mediaId)
    }

    fun clear() = entries.clear()

    /** Resolves [track] again, such as after its stream moved. Blocks like [items]. */
    fun uri(track: Track): String? = resolve(track)

    fun metadata(track: Track): MediaMetadata.Builder = MediaMetadata.Builder()
        .setTitle(track.title)
        .setArtist(track.artistName)
        .setAlbumTitle(track.albumTitle)
        .setArtworkUri(artwork(track.artworkUrl))
        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

    fun artworkUri(url: String?): Uri? = artwork(url)
}
