package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold

/** Saved playback position of one item. */
data class PlaybackProgress(val positionMs: Long, val durationMs: Long?, val played: Boolean, val updatedAtMs: Long)

/** A source of an item's bytes, with what the cache needs to decide what to evict. */
data class StoredSource(val source: MediaSource, val sizeBytes: Long?, val pinned: Boolean, val addedAtMs: Long)

/** A genre as tagged on local tracks, with how many tracks carry it. */
data class Genre(val name: String, val tracks: Long)

data class PlaylistSummary(val id: Long, val name: String, val items: Long)

/** A file the scanner read, and the track it became. */
data class ScannedFile(val uri: String, val sizeBytes: Long, val modifiedAtMs: Long, val trackId: MediaId)

/** Where playback was: [index] into the saved queue, and [repeat] as the player names it. */
data class SavedPosition(val index: Int, val positionMs: Long, val shuffle: Boolean, val repeat: String)

data class SavedQueue(val tracks: List<Track>, val position: SavedPosition)

/** A torrent the app streamed from: [link] adds it again after a restart. */
data class StoredTorrent(val infoHash: String, val link: String, val name: String)

/**
 * What the resolver found for a catalog item: a torrent, or that none fits. [searchFailed]
 * means the miss came from a failed search or silent torrents, not from no fitting result.
 */
data class Finding(val found: Boolean, val infoHash: String?, val checkedAtMs: Long, val searchFailed: Boolean = false)

/** How far the resolver got with one candidate torrent. */
enum class CandidateState { Untried, Chosen, Fits, Unfit, Unreachable, Stalled }

/**
 * A torrent the resolver considered for an album, tried in [rank] order. [matched] tracks and
 * live [peers] are known once it was tried.
 */
data class TorrentCandidate(
    val link: String,
    val title: String,
    val seeders: Int?,
    val webSeed: Boolean,
    val sizeBytes: Long?,
    val rank: Int,
    val state: CandidateState,
    val infoHash: String? = null,
    val matched: Int? = null,
    val peers: Int? = null,
)

/** Library keys of what can be kept offline. */
object OfflineKey {
    fun album(id: MediaId) = id.value

    fun playlist(id: Long) = "playlist:$id"
}

/** A cached file, with when it was last played, or cached if never. */
data class CacheEntry(val itemId: MediaId, val path: String, val sizeBytes: Long, val pinned: Boolean, val lastUsedMs: Long)

/** The local library: every catalog item the app knows, where its bytes are, and what was played. */
class MediaLibrary(private val db: MediaDatabase) {
    private val media get() = db.mediaQueries
    private val playback get() = db.playbackQueries
    private val collection get() = db.collectionQueries
    private val queue get() = db.queueQueries
    private val stream get() = db.streamQueries
    private val settings get() = db.settingsQueries

    /** Adds [item] or updates it in place. A [Book]'s chapters are replaced. */
    fun upsert(item: CatalogItem, nowMs: Long) = db.transaction {
        val row = item.toRow(nowMs)
        val updated = media.updateItem(
            kind = row.kind, title = row.title, subtitle = row.subtitle, subtitle_id = row.subtitle_id,
            parent_id = row.parent_id, parent_title = row.parent_title, sort_title = row.sort_title,
            number = row.number, disc_number = row.disc_number, season_number = row.season_number,
            year = row.year, genre = row.genre, duration_ms = row.duration_ms, artwork_url = row.artwork_url,
            overview = row.overview, feed_url = row.feed_url, enclosure_url = row.enclosure_url,
            published_at = row.published_at, id = row.id,
        ).value
        if (updated == 0L) media.insertItem(row)
        if (item is Book) {
            media.deleteChapters(item.id.value)
            item.chapters.forEach { media.insertChapter(item.id.value, it.startMs, it.title) }
        }
    }

    fun item(id: MediaId): CatalogItem? = media.item(id.value).executeAsOneOrNull()?.toItem()

    /** An album's tracks, a show's seasons and episodes, or a podcast's episodes, in order. */
    fun children(parent: MediaId): List<CatalogItem> = media.children(parent.value).executeAsList().map { it.toItem() }

    fun remove(id: MediaId) = db.transaction {
        media.deleteItem(id.value)
        media.deleteChapters(id.value)
    }

    /**
     * Items whose title or artist, show or author line has words starting with each word of
     * [text], limited to [kinds] (artists, albums and shows count as their media's kind).
     */
    fun search(text: String, kinds: Set<MediaKind> = MediaKind.entries.toSet(), limit: Long = 50): List<CatalogItem> {
        val query = ftsQuery(text) ?: return emptyList()
        val rowKinds = kinds.flatMap { rowKindsOf(it) }
        if (rowKinds.isEmpty()) return emptyList()
        return media.search(query, rowKinds, limit).executeAsList().map { it.toItem() }
    }

    fun saveProgress(id: MediaId, progress: PlaybackProgress) = playback.saveProgress(
        Progress(id.value, progress.positionMs, progress.durationMs, if (progress.played) 1 else 0, progress.updatedAtMs),
    )

    fun progress(id: MediaId): PlaybackProgress? = playback.progress(id.value).executeAsOneOrNull()
        ?.let { PlaybackProgress(it.position_ms, it.duration_ms, it.played != 0L, it.updated_at) }

    fun recordPlay(id: MediaId, atMs: Long) = playback.recordPlay(id.value, atMs)

    fun recentlyPlayed(limit: Long = 20): List<CatalogItem> =
        playback.recentlyPlayed(limit).executeAsList().map { it.toItem() }

    /** Unfinished items with a saved position, newest first. */
    fun inProgress(limit: Long = 20): List<CatalogItem> =
        playback.inProgress(limit).executeAsList().map { it.toItem() }

    fun addSource(id: MediaId, stored: StoredSource) {
        val (kind, location, index) = stored.source.columns()
        playback.addSource(
            Source(id.value, kind, location, index, stored.sizeBytes, if (stored.pinned) 1 else 0, stored.addedAtMs),
        )
    }

    fun sources(id: MediaId): List<StoredSource> = playback.sources(id.value).executeAsList().map {
        val source = when (it.kind) {
            "user" -> MediaSource.UserFile(it.location)
            "cache" -> MediaSource.CachedFile(it.location)
            "torrent" -> MediaSource.TorrentFile(it.location, it.file_index?.toInt() ?: 0)
            else -> MediaSource.Remote(it.location)
        }
        StoredSource(source, it.size_bytes, it.pinned != 0L, it.added_at)
    }

    fun removeSource(id: MediaId, source: MediaSource) {
        val (kind, location) = source.columns()
        playback.removeSource(id.value, kind, location)
    }

    // Music browsing. Flows emit again whenever the tables they read change.

    /** Every artist; one without a photo shows the cover of their newest album, or of a track. */
    fun artists(): Flow<List<Artist>> = combine(
        artistsWithoutCovers(),
        media.artistCovers().asFlow().mapToList(Dispatchers.Default),
    ) { artists, rows ->
        val covers = HashMap<String, String>()
        rows.forEach { (artist, url) -> if (artist != null && url != null) covers.putIfAbsent(artist, url) }
        artists.map { if (it.artworkUrl == null) it.copy(artworkUrl = covers[it.id.value]) else it }
    }

    /** Every artist with only their own photo, if they have one. */
    fun artistsWithoutCovers(): Flow<List<Artist>> = media.itemsOfKind(ARTIST, NO_LIMIT).listFlow()

    fun setArtwork(id: MediaId, url: String?) = media.setArtwork(url, id.value)

    fun albums(): Flow<List<Album>> = media.itemsOfKind(ALBUM, NO_LIMIT).listFlow()

    fun tracks(): Flow<List<Track>> = media.itemsOfKind(TRACK, NO_LIMIT).listFlow()

    fun albumsBy(artist: MediaId): Flow<List<Album>> = media.albumsByArtist(artist.value).listFlow()

    fun tracksBy(artist: MediaId): Flow<List<Track>> = media.tracksByArtist(artist.value).listFlow()

    fun tracksOf(album: MediaId): Flow<List<Track>> = media.children(album.value).listFlow()

    fun genres(): Flow<List<Genre>> = media.genres().asFlow().mapToList(Dispatchers.Default)
        .map { rows -> rows.map { Genre(it.genre, it.tracks) } }

    fun tracksIn(genre: String): Flow<List<Track>> = media.tracksByGenre(genre).listFlow()

    fun recentlyPlayedFlow(limit: Long = 20): Flow<List<CatalogItem>> = playback.recentlyPlayed(limit).listFlow()

    fun mostPlayed(kind: MediaKind, limit: Long = 20): Flow<List<CatalogItem>> {
        val rowKind = rowKindsOf(kind).last()
        return playback.mostPlayed(rowKind, limit).listFlow()
    }

    // Likes and playlists.

    fun setLiked(id: MediaId, liked: Boolean, nowMs: Long) {
        if (liked) collection.like(id.value, nowMs) else collection.unlike(id.value)
    }

    fun isLiked(id: MediaId): Flow<Boolean> =
        collection.isLiked(id.value).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    fun likedTracks(): Flow<List<Track>> = collection.likedTracks().listFlow()

    fun playlists(): Flow<List<PlaylistSummary>> = collection.playlists().asFlow().mapToList(Dispatchers.Default)
        .map { rows -> rows.map { PlaylistSummary(it.id, it.name, it.items) } }

    fun createPlaylist(name: String, nowMs: Long): Long = db.transactionWithResult {
        collection.createPlaylist(name, nowMs)
        collection.lastInsertId().executeAsOne()
    }

    fun renamePlaylist(id: Long, name: String) = collection.renamePlaylist(name, id)

    fun deletePlaylist(id: Long) = db.transaction {
        collection.clearPlaylist(id)
        collection.deletePlaylist(id)
    }

    fun playlistTracks(id: Long): Flow<List<Track>> = collection.playlistTracks(id).listFlow()

    /** Replaces the playlist's items, in this order. */
    fun setPlaylistItems(id: Long, items: List<MediaId>) = db.transaction {
        collection.clearPlaylist(id)
        items.forEachIndexed { position, item -> collection.insertPlaylistItem(id, position.toLong(), item.value) }
    }

    fun addToPlaylist(id: Long, items: List<MediaId>) = db.transaction {
        val start = collection.playlistTracks(id).executeAsList().size
        items.forEachIndexed { i, item -> collection.insertPlaylistItem(id, (start + i).toLong(), item.value) }
    }

    /** Keeps [collection] offline, or stops; it is an [OfflineKey]. */
    fun setKept(collection: String, kept: Boolean, nowMs: Long) {
        if (kept) this.collection.keep(collection, nowMs) else this.collection.unkeep(collection)
    }

    fun isKept(collection: String): Flow<Boolean> =
        this.collection.isKept(collection).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    /** Tracks of every kept album and playlist. */
    fun keptTracks(): List<Track> = collection.keptTracks().executeAsList().map { it.toItem() as Track }

    // Folders and what the scanner saw in them.

    fun folders(): Flow<List<String>> = collection.folders().asFlow().mapToList(Dispatchers.Default)
        .map { rows -> rows.map { it.uri } }

    fun folderList(): List<String> = collection.folders().executeAsList().map { it.uri }

    fun addFolder(uri: String, nowMs: Long) = collection.addFolder(uri, nowMs)

    /** Forgets [uri] and everything scanned from it, then drops albums and artists left empty. */
    fun removeFolder(uri: String) = db.transaction {
        collection.scannedFiles(uri).executeAsList().forEach { collection.removeScannedFile(it.uri) }
        collection.removeFolder(uri)
        pruneOrphans()
    }

    fun scannedFiles(folder: String): List<ScannedFile> =
        collection.scannedFiles(folder).executeAsList().map {
            ScannedFile(it.uri, it.size_bytes, it.modified_at, MediaId(it.track_id))
        }

    fun saveScannedFile(folder: String, file: ScannedFile) = collection.upsertScannedFile(
        Scanned_file(file.uri, folder, file.sizeBytes, file.modifiedAtMs, file.trackId.value),
    )

    fun forgetScannedFile(uri: String) = collection.removeScannedFile(uri)

    /** Deletes local tracks no file points at, then the albums and artists they left empty. */
    fun pruneOrphans() = db.transaction {
        collection.orphanTracks().executeAsList().forEach { id ->
            media.deleteItem(id)
            playback.removeSourcesOf(id)
        }
        collection.emptyAlbums().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyArtists().executeAsList().forEach { media.deleteItem(it) }
    }

    // The player's queue, kept across restarts.

    /** Replaces the saved queue. [items] is in playing order; [index] points into it. */
    fun saveQueue(items: List<MediaId>, position: SavedPosition) = db.transaction {
        queue.clearQueue()
        items.forEachIndexed { i, id -> queue.insertQueueItem(i.toLong(), id.value) }
        savePosition(position)
    }

    fun savePosition(position: SavedPosition) = queue.savePlayer(
        position.index.toLong(), position.positionMs, if (position.shuffle) 1 else 0, position.repeat,
    )

    /** The saved queue, without items that left the library since. Null when nothing was saved. */
    fun savedQueue(): SavedQueue? = db.transactionWithResult {
        val player = queue.savedPlayer().executeAsOneOrNull() ?: return@transactionWithResult null
        val ids = queue.savedQueueIds().executeAsList()
        val tracks = queue.savedQueue().executeAsList().map { it.toItem() }.filterIsInstance<Track>()
        if (tracks.isEmpty()) return@transactionWithResult null
        // Removed tracks shift the queue, so find the saved current item among those left.
        val currentId = ids.getOrNull(player.current_position.toInt())
        val index = tracks.indexOfFirst { it.id.value == currentId }
        SavedQueue(
            tracks,
            SavedPosition(
                index = index.coerceAtLeast(0),
                positionMs = if (index >= 0) player.position_ms else 0,
                shuffle = player.shuffle != 0L,
                repeat = player.repeat_mode,
            ),
        )
    }

    fun setting(key: String): String? = settings.setting(key).executeAsOneOrNull()

    /** Saves [value] under [key]; null removes it. */
    fun saveSetting(key: String, value: String?) {
        if (value == null) settings.removeSetting(key) else settings.saveSetting(key, value)
    }

    /** Runs [block] in one transaction, so a scan's many writes notify observers once. */
    fun batch(block: () -> Unit) = db.transaction { block() }

    fun saveTorrent(torrent: StoredTorrent, nowMs: Long) =
        stream.saveTorrent(Torrent(torrent.infoHash, torrent.link, torrent.name, nowMs))

    fun torrent(infoHash: String): StoredTorrent? =
        stream.torrent(infoHash).executeAsOneOrNull()?.let { StoredTorrent(it.info_hash, it.link, it.name) }

    fun forgetTorrent(infoHash: String) = stream.forgetTorrent(infoHash)

    fun saveFinding(id: MediaId, finding: Finding) = stream.saveResolution(
        Resolution(
            id.value,
            when {
                finding.found -> "found"
                finding.searchFailed -> "failed"
                else -> "missing"
            },
            finding.infoHash, finding.checkedAtMs,
        ),
    )

    fun finding(id: MediaId): Finding? = stream.resolution(id.value).executeAsOneOrNull()?.toFinding()

    /** Findings for [parent]'s children, such as an album's tracks, by item. */
    fun findingsUnder(parent: MediaId): Map<MediaId, Finding> =
        stream.resolutionsUnder(parent.value).executeAsList().associate { MediaId(it.item_id) to it.toFinding() }

    fun candidates(album: MediaId): List<TorrentCandidate> = stream.candidates(album.value).executeAsList().map {
        TorrentCandidate(
            it.link, it.title, it.seeders?.toInt(), it.web_seed != 0L, it.size_bytes, it.rank.toInt(),
            CandidateState.valueOf(it.state.replaceFirstChar(Char::uppercase)), it.info_hash, it.matched?.toInt(),
            it.peers?.toInt(),
        )
    }

    /** Replaces [album]'s candidates. */
    fun saveCandidates(album: MediaId, candidates: List<TorrentCandidate>) = db.transaction {
        stream.clearCandidates(album.value)
        candidates.forEach { saveCandidate(album, it) }
    }

    fun saveCandidate(album: MediaId, c: TorrentCandidate) = stream.saveCandidate(
        Candidate(
            album.value, c.link, c.title, c.seeders?.toLong(), if (c.webSeed) 1 else 0, c.sizeBytes, c.rank.toLong(),
            c.state.name.lowercase(), c.infoHash, c.matched?.toLong(), c.peers?.toLong(),
        ),
    )

    /** Every cached file, least recently played first. */
    fun cacheEntries(): List<CacheEntry> = stream.cacheEntries().executeAsList().map {
        CacheEntry(MediaId(it.item_id), it.location, it.size_bytes ?: 0, it.pinned, it.last_used)
    }

    /** Info hashes whose torrent still has to serve a file that isn't cached yet. */
    fun torrentsInUse(): Set<String> = stream.torrentsInUse().executeAsList().toSet()

    /**
     * Counts changes to any item's sources, for availability badges. A count, not Unit, so
     * Compose state sees each change as a new value.
     */
    fun sourcesChanged(): Flow<Long> = stream.cacheEntries().asFlow().runningFold(0L) { n, _ -> n + 1 }

    private fun Resolution.toFinding() = Finding(state == "found", info_hash, checked_at, searchFailed = state == "failed")

    @Suppress("UNCHECKED_CAST")
    private fun <T : CatalogItem> Query<Item>.listFlow(): Flow<List<T>> =
        asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { it.toItem() as T } }

    private fun MediaSource.columns(): Triple<String, String, Long?> = when (this) {
        is MediaSource.UserFile -> Triple("user", path, null)
        is MediaSource.CachedFile -> Triple("cache", path, null)
        is MediaSource.TorrentFile -> Triple("torrent", infoHash, fileIndex.toLong())
        is MediaSource.Remote -> Triple("remote", url, null)
    }

    private fun Item.toItem(): CatalogItem {
        val id = MediaId(id)
        val parent = parent_id?.let(::MediaId)
        val subtitleId = subtitle_id?.let(::MediaId)
        val duration = duration_ms
        return when (kind) {
            ARTIST -> Artist(id, title, artwork_url)
            ALBUM -> Album(id, title, subtitleId, subtitle, year?.toInt(), artwork_url)
            TRACK -> Track(
                id, title, subtitleId, subtitle, parent, parent_title, number?.toInt(), disc_number?.toInt(),
                genre, duration, artwork_url,
            )
            MOVIE -> Movie(id, title, year?.toInt(), overview, duration, artwork_url)
            SHOW -> Show(id, title, year?.toInt(), overview, artwork_url)
            SEASON -> Season(id, requireNotNull(parent), number?.toInt() ?: 0, title, artwork_url)
            EPISODE -> Episode(
                id, title, requireNotNull(parent), season_number?.toInt() ?: 0, number?.toInt() ?: 0, duration,
                artwork_url,
            )
            PODCAST -> Podcast(id, title, subtitle, feed_url, artwork_url)
            PODCAST_EPISODE -> PodcastEpisode(
                id, title, requireNotNull(parent), published_at, enclosure_url, duration, artwork_url,
            )
            BOOK -> Book(
                id, title, subtitle,
                media.chapters(id.value).executeAsList().map { Chapter(it.title, it.start_ms) },
                duration, artwork_url,
            )
            else -> error("Unknown item kind '$kind' for $id")
        }
    }

    internal companion object {
        const val ARTIST = "artist"
        const val ALBUM = "album"
        const val TRACK = "track"
        const val MOVIE = "movie"
        const val SHOW = "show"
        const val SEASON = "season"
        const val EPISODE = "episode"
        const val PODCAST = "podcast"
        const val PODCAST_EPISODE = "podcast_episode"
        const val BOOK = "book"

        /** SQLite's LIMIT for "no limit". */
        const val NO_LIMIT = -1L

        fun rowKindsOf(kind: MediaKind) = when (kind) {
            MediaKind.Music -> listOf(ARTIST, ALBUM, TRACK)
            MediaKind.Video -> listOf(MOVIE, SHOW, SEASON, EPISODE)
            MediaKind.Podcast -> listOf(PODCAST, PODCAST_EPISODE)
            MediaKind.Audiobook -> listOf(BOOK)
        }

        /** Prefix match on every word. Only letters and digits survive, lowercased so OR and NEAR stay words. */
        fun ftsQuery(text: String): String? = text.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ") { "${it.lowercase()}*" }

        /** Sorts "The Beatles" under B, as music and video apps do. */
        fun sortTitle(title: String): String {
            val lower = title.trim().lowercase()
            val article = listOf("the ", "a ", "an ").firstOrNull { lower.startsWith(it) && lower.length > it.length }
            return if (article != null) lower.removePrefix(article) else lower
        }

        fun CatalogItem.toRow(nowMs: Long): Item {
            fun row(
                kind: String,
                subtitle: String? = null,
                subtitleId: MediaId? = null,
                parent: MediaId? = null,
                parentTitle: String? = null,
                number: Int? = null,
                disc: Int? = null,
                season: Int? = null,
                year: Int? = null,
                genre: String? = null,
                duration: Long? = null,
                overview: String? = null,
                feed: String? = null,
                enclosure: String? = null,
                published: Long? = null,
                sort: String = sortTitle(title),
            ) = Item(
                id.value, kind, title, subtitle, subtitleId?.value, parent?.value, parentTitle, sort,
                number?.toLong(), disc?.toLong(), season?.toLong(), year?.toLong(), genre, duration, artworkUrl,
                overview, feed, enclosure, published, nowMs,
            )
            return when (this) {
                is Artist -> row(ARTIST)
                is Album -> row(ALBUM, subtitle = artistName, subtitleId = artistId, parent = artistId, year = year)
                is Track -> row(
                    TRACK, subtitle = artistName, subtitleId = artistId, parent = albumId, parentTitle = albumTitle,
                    number = trackNumber, disc = discNumber, genre = genre, duration = durationMs,
                )
                is Movie -> row(MOVIE, year = year, duration = durationMs, overview = overview)
                is Show -> row(SHOW, year = year, overview = overview)
                is Season -> row(SEASON, parent = showId, number = number)
                is Episode -> row(
                    EPISODE, parent = showId, number = episodeNumber, season = seasonNumber, duration = durationMs,
                )
                is Podcast -> row(PODCAST, subtitle = author, feed = feedUrl)
                is PodcastEpisode -> row(
                    PODCAST_EPISODE, parent = podcastId, duration = durationMs, enclosure = enclosureUrl,
                    published = publishedAtMs,
                )
                is Book -> row(BOOK, subtitle = author, duration = durationMs)
            }
        }
    }
}
