package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.streaming.BookResolver
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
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
 * Albums, books and playlists kept offline, and tracks, movies and episodes kept on their own:
 * every track, part or video downloads in full, and the cache never evicts them (it reads the kept
 * list itself). Unkept ones become evictable again.
 */
class OfflineKeeper(
    private val library: MediaLibrary,
    private val resolver: AlbumResolver,
    private val follower: StreamFollower,
    private val sources: SourceResolver,
    /** Finds copies of kept Open Library books; null leaves them waiting. */
    private val books: BookResolver? = null,
    /** Finds a source for a kept TMDB movie or episode that has none; null leaves them waiting. */
    private val findVideo: (suspend (MediaId) -> Unit)? = null,
    private val now: () -> Long,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** [key] is an [ca.taibo.mediaplayer.db.OfflineKey]. */
    fun setKept(key: String, kept: Boolean) {
        library.setKept(key, kept, now())
        if (kept) wake.trySend(Unit)
    }

    /** Keeps or stops keeping all of [keys] at once, as for a season or a selection. */
    fun setKept(keys: Collection<String>, kept: Boolean) {
        if (keys.isEmpty()) return
        val at = now()
        library.batch { keys.forEach { library.setKept(it, kept, at) } }
        if (kept) wake.trySend(Unit)
    }

    fun isKept(key: String) = library.isKept(key)

    /** Which of [keys] are kept, following changes. */
    fun keptAmong(keys: Collection<String>) = library.keptAmong(keys)

    /** Which of [ids] are on the device, downloaded or the user's own files. */
    fun onDevice(ids: Collection<MediaId>): Set<MediaId> = ids.filter { sources.playable(it) is PlaySource.Local }.toSet()

    /** How many of [ids] are on the device, of all of them: for videos and lone tracks, which may wait on a source. */
    fun itemsProgress(ids: List<MediaId>): OfflineProgress =
        OfflineProgress(ids.count { sources.playable(it) is PlaySource.Local }, ids.size)

    fun progress(tracks: List<Track>): OfflineProgress = progressOf(tracks.map { it.id })

    /** How much of [book]'s parts are on the device; none before a copy is found. */
    fun bookProgress(book: MediaId): OfflineProgress = progressOf(library.children(book).filterIsInstance<BookPart>().map { it.id })

    private fun progressOf(ids: List<MediaId>): OfflineProgress {
        val playable = ids.mapNotNull { sources.playable(it) }
        return OfflineProgress(playable.count { it is PlaySource.Local }, playable.size)
    }

    /**
     * Finds sources for kept catalog tracks that have none and copies of kept catalog books with
     * no parts, then downloads every track and part that streams. Misses wait out the resolvers'
     * retry delays.
     */
    suspend fun sync() {
        val tracks = library.keptTracks()
        tracks.filter { sources.playable(it.id) == null }.mapNotNull { it.albumId }.distinct().forEach { albumId ->
            val album = library.item(albumId) as? Album ?: return@forEach
            if (!CatalogIds.isCatalog(album.id)) return@forEach
            runCatching { resolver.resolve(album, library.children(albumId).filterIsInstance<Track>()) }
        }
        books?.let { resolver ->
            library.keptBooks().filter { CatalogIds.workId(it.id) != null && library.children(it.id).isEmpty() }
                .forEach { runCatching { resolver.resolve(it) } }
        }
        val videos = library.keptVideos()
        findVideo?.let { find ->
            // A season pack found for the first episode gives the rest their sources.
            videos.forEach { if (sources.playable(it, fromServer = false) == null) runCatching { find(it) } }
        }
        tracks.forEach { follower.fetch(it.id) }
        library.keptParts().forEach { follower.fetch(it.id) }
        videos.forEach { follower.fetch(it) }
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
