package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How much of a kept collection is on the device: [done] of the [total] tracks that have a source. */
data class OfflineProgress(val done: Int, val total: Int) {
    val complete get() = total > 0 && done >= total
}

/**
 * Albums and playlists kept offline: every track downloads in full, and the cache never evicts
 * them (it reads the kept list itself). Unkept tracks become evictable again.
 */
class OfflineKeeper(
    private val library: MediaLibrary,
    private val resolver: AlbumResolver,
    private val follower: StreamFollower,
    private val sources: SourceResolver,
    private val now: () -> Long,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** [key] is an [ca.taibo.mediaplayer.db.OfflineKey]. */
    fun setKept(key: String, kept: Boolean) {
        library.setKept(key, kept, now())
        if (kept) wake.trySend(Unit)
    }

    fun isKept(key: String) = library.isKept(key)

    fun progress(tracks: List<Track>): OfflineProgress {
        val playable = tracks.mapNotNull { sources.playable(it.id) }
        return OfflineProgress(playable.count { it is PlaySource.Local }, playable.size)
    }

    /** Finds sources for kept catalog tracks that have none, then downloads every one that streams. */
    suspend fun sync() {
        val tracks = library.keptTracks()
        tracks.filter { sources.playable(it.id) == null }.mapNotNull { it.albumId }.distinct().forEach { albumId ->
            val album = library.item(albumId) as? Album ?: return@forEach
            if (!CatalogIds.isCatalog(album.id)) return@forEach
            runCatching { resolver.resolve(album, library.children(albumId).filterIsInstance<Track>()) }
        }
        tracks.forEach { follower.fetch(it.id) }
    }

    /** Syncs at once, after each keep, and every few minutes for downloads that failed. */
    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.Default) {
            while (true) {
                runCatching { sync() }
                withTimeoutOrNull(SYNC_EVERY_MS) { wake.receive() }
            }
        }
    }

    private companion object {
        const val SYNC_EVERY_MS = 3 * 60_000L
    }
}
