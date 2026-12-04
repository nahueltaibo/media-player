package ca.taibo.mediaplayer.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.playback.QueueEntry
import ca.taibo.mediaplayer.streaming.PlaySource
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
    private val available: (Playable) -> Boolean = { true },
) {
    private val entries = ConcurrentHashMap<String, QueueEntry>()
    private val speeds = ConcurrentHashMap<String, Float>()
    private val nextKey = AtomicLong(1)

    /**
     * With [lazy], tracks resolve through [resolver] only as the player loads them, so one slow
     * torrent holds up one track, not the whole queue a car is waiting for.
     */
    fun items(items: List<Playable>, lazy: Boolean = false, speed: Float? = null): List<MediaItem> = items.mapNotNull { item ->
        val key = nextKey.getAndIncrement()
        val uri = if (lazy) "$LAZY_SCHEME:$key".takeIf { available(item) } else resolve(item)
        uri ?: return@mapNotNull null
        val entry = QueueEntry(key, item)
        entries[entry.key.toString()] = entry
        speed?.let { speeds[entry.key.toString()] = it }
        MediaItem.Builder()
            .setMediaId(entry.key.toString())
            .setUri(uri)
            .setMediaMetadata(metadata(item).setIsPlayable(true).setIsBrowsable(false).build())
            .build()
    }

    /**
     * The speed [mediaId] was queued to play at, for a spoken item. The service reads it in the
     * same process as the item starts, wherever the play came from.
     */
    fun speed(mediaId: String): Float? = speeds[mediaId]

    /**
     * Keeps [mediaId]'s speed after the user changed it, so reloading it keeps the new one. Every
     * part of the same book takes it too, or the service would set the old one at the next part.
     */
    fun setSpeed(mediaId: String, speed: Float) {
        val entry = entries[mediaId] ?: return
        speeds[mediaId] = speed
        val book = (entry.item as? BookPart)?.bookId ?: return
        entries.forEach { (id, e) -> if ((e.item as? BookPart)?.bookId == book) speeds[id] = speed }
    }

    /** Turns a lazy item's address into the track's own when the player opens it. */
    val resolver = ResolvingDataSource.Resolver { spec: DataSpec ->
        if (spec.uri.scheme != LAZY_SCHEME) return@Resolver spec
        val item = entries[spec.uri.schemeSpecificPart]?.item ?: throw IOException("That queue item is gone.")
        val uri = resolve(item) ?: throw IOException("${item.title} can't play now.")
        spec.withUri(Uri.parse(uri))
    }

    fun entry(mediaId: String): QueueEntry? = entries[mediaId]

    /** Whether [uri] is a queued episode's http enclosure asked for over https instead. */
    fun isUpgraded(uri: String): Boolean = entries.values.any { entry ->
        val enclosure = (entry.item as? PodcastEpisode)?.enclosureUrl ?: return@any false
        val remote = PlaySource.Remote(enclosure)
        remote.upgraded && remote.uri() == uri
    }

    fun forget(mediaId: String) {
        entries.remove(mediaId)
        speeds.remove(mediaId)
    }

    fun clear() {
        entries.clear()
        speeds.clear()
    }

    /** Resolves [item] again, such as after its stream moved. Blocks like [items]. */
    fun uri(item: Playable): String? = resolve(item)

    fun metadata(item: Playable): MediaMetadata.Builder = when (item) {
        is Track -> MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artistName)
            .setAlbumTitle(item.albumTitle)
            .setArtworkUri(artwork(item.artworkUrl))
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
        // The lock screen shows the podcast's name under the episode, as a track's artist.
        is PodcastEpisode -> MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.podcastTitle)
            .setAlbumTitle(item.podcastTitle)
            .setArtworkUri(artwork(item.artworkUrl))
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
        // The lock screen shows the book and its author, not the file.
        is BookPart -> MediaMetadata.Builder()
            .setTitle(item.bookTitle ?: item.title)
            .setArtist(item.author)
            .setAlbumTitle(item.bookTitle)
            .setArtworkUri(artwork(item.artworkUrl))
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
        else -> MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtworkUri(artwork(item.artworkUrl))
    }

    fun artworkUri(url: String?): Uri? = artwork(url)

    private companion object {
        const val LAZY_SCHEME = "mediaplayer-queue"
    }
}
