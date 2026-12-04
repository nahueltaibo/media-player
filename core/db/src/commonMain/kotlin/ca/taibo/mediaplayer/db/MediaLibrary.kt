package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Podcast
import ca.taibo.mediaplayer.model.PodcastEpisode
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoItem
import ca.taibo.mediaplayer.model.VideoQuality
import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold

/** Saved playback position of one item. */
data class PlaybackProgress(val positionMs: Long, val durationMs: Long?, val played: Boolean, val updatedAtMs: Long)

/** A source of an item's bytes, with what the cache needs to decide what to evict. */
data class StoredSource(val source: MediaSource, val sizeBytes: Long?, val pinned: Boolean, val addedAtMs: Long)

/** A genre as tagged on local tracks, with how many tracks carry it. */
data class Genre(val name: String, val tracks: Long)

data class PlaylistSummary(val id: Long, val name: String, val items: Long)

/** A folder the user picked, and the kind of media read from it. */
data class LibraryFolder(val uri: String, val kind: FolderKind)

sealed interface AddFolderResult {
    data object Added : AddFolderResult

    /** Nothing was saved: the folder is, contains or sits inside [existingUri], a [existingKind] folder. */
    data class Overlaps(val existingUri: String, val existingKind: FolderKind) : AddFolderResult
}

private val FolderKind.column get() = name.lowercase()

private fun Folder.toFolder() = LibraryFolder(uri, FolderKind.entries.first { it.column == kind })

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

/** Why an album was suggested: a gap in an artist the user plays, or a similar artist's album. */
enum class SuggestionOrigin { Gap, Similar }

/**
 * How far a suggestion got: a [Candidate] waits for a search check, [Searched] had a live hit,
 * [Verified] has a fast torrent with peers, [Stale] lost it, [Missing] found nothing.
 */
enum class SuggestionState { Candidate, Searched, Verified, Stale, Missing }

/**
 * A catalog album suggested to the user. [albumId] is its library id and [catalogId] the
 * catalog's; [seedArtist] is the library artist whose listening led to it.
 */
data class SuggestedAlbum(
    val albumId: MediaId,
    val catalogId: String,
    val origin: SuggestionOrigin,
    val seedArtist: MediaId,
    val artistName: String,
    val catalogArtistId: String,
    val title: String,
    val year: Int?,
    val kind: String,
    val coverUrl: String,
    val score: Double,
    val state: SuggestionState,
    val checkedAtMs: Long,
    val createdAtMs: Long,
)

/** A library artist's MusicBrainz id and catalog id; null where no exact match was found. */
data class ArtistLink(val mbid: String?, val catalogId: String?, val checkedAtMs: Long)

/** What the user did with each artist's music, as affinity reads it. */
data class ArtistSignals(
    val playTimes: Map<MediaId, List<Long>>,
    val likes: Map<MediaId, Long>,
    val playlistEntries: Map<MediaId, Long>,
    val keptAlbums: Map<MediaId, Long>,
)

/** What TMDB says about one movie, show, season or episode. */
data class VideoMatch(
    val tmdbId: Long,
    val title: String,
    val year: Int? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val cast: List<String> = emptyList(),
)

/** A local episode of a show matched to TMDB show [showTmdbId]. */
data class EpisodeToMatch(val id: MediaId, val showId: MediaId, val season: Int, val number: Int, val showTmdbId: Long)

/** A podcast episode with how far it was played, for its row. */
data class EpisodeRow(val episode: PodcastEpisode, val progress: PlaybackProgress?)

/** A book with how far it was played, for the Books grid. Its chapters aren't loaded. */
data class BookRow(val book: Book, val progress: PlaybackProgress?)

/** A cached file, with when it was last played, or cached if never. */
data class CacheEntry(val itemId: MediaId, val path: String, val sizeBytes: Long, val pinned: Boolean, val lastUsedMs: Long)

/** The local library: every catalog item the app knows, where its bytes are, and what was played. */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaLibrary(private val db: MediaDatabase) {
    private val media get() = db.mediaQueries
    private val playback get() = db.playbackQueries
    private val collection get() = db.collectionQueries
    private val queue get() = db.queueQueries
    private val stream get() = db.streamQueries
    private val settings get() = db.settingsQueries
    private val podcasts get() = db.podcastQueries

    private val _streams = MutableStateFlow(true)

    /** Whether torrents can play now. While false, browsing lists only files on the device. */
    val streams: StateFlow<Boolean> = _streams.asStateFlow()

    fun setStreams(on: Boolean) {
        _streams.value = on
    }

    private val streamsArg get() = if (_streams.value) 1L else 0L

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
        // An episode plays from its enclosure until it is downloaded.
        if (item is PodcastEpisode) {
            playback.removeSourcesOfKind(item.id.value, REMOTE_SOURCE)
            item.enclosureUrl?.let { addSource(item.id, StoredSource(MediaSource.Remote(it), null, pinned = false, addedAtMs = nowMs)) }
        }
        if (item is Book) {
            media.deleteChapters(item.id.value)
            item.chapters.forEach { media.insertChapter(item.id.value, it.startMs, it.title) }
        }
    }

    fun item(id: MediaId): CatalogItem? = media.item(id.value).executeAsOneOrNull()?.toItem()

    /** An album's tracks, a show's seasons and episodes, a podcast's episodes or a book's parts, in order. */
    fun children(parent: MediaId): List<CatalogItem> = media.children(parent.value).executeAsList().map { it.toItem() }

    fun remove(id: MediaId) = db.transaction {
        media.deleteItem(id.value)
        media.deleteChapters(id.value)
        playback.removeSourcesOf(id.value)
    }

    /**
     * Items whose title or artist, show or author line has words starting with each word of
     * [text], limited to [kinds] (artists, albums and shows count as their media's kind).
     */
    fun search(
        text: String,
        kinds: Set<MediaKind> = MediaKind.entries.toSet(),
        limit: Long = 50,
        /** Leaves out artists, albums and tracks that can't play now, as browsing does. */
        playableOnly: Boolean = false,
    ): List<CatalogItem> {
        val query = ftsQuery(text) ?: return emptyList()
        val rowKinds = kinds.flatMap { rowKindsOf(it) }
        if (rowKinds.isEmpty()) return emptyList()
        val rows = if (playableOnly) media.searchPlayable(query, rowKinds, streamsArg, limit) else media.search(query, rowKinds, limit)
        return rows.executeAsList().map { it.toItem() }
    }

    fun saveProgress(id: MediaId, progress: PlaybackProgress) = playback.saveProgress(
        Progress(id.value, progress.positionMs, progress.durationMs, if (progress.played) 1 else 0, progress.updatedAtMs),
    )

    fun progress(id: MediaId): PlaybackProgress? = playback.progress(id.value).executeAsOneOrNull()
        ?.let { PlaybackProgress(it.position_ms, it.duration_ms, it.played != 0L, it.updated_at) }

    fun recordPlay(id: MediaId, atMs: Long) = db.transaction {
        playback.recordPlay(id.value, atMs)
        media.engage(id.value)
    }

    /** Of [kinds], most recent first. */
    fun recentlyPlayed(limit: Long = 20, kinds: Set<MediaKind> = SPOKEN_AND_MUSIC): List<CatalogItem> =
        playback.recentlyPlayed(kinds.flatMap(::rowKindsOf), streamsArg, limit).executeAsList().map { it.toItem() }

    /** Unfinished items with a saved position, newest first. */
    fun inProgress(limit: Long = 20): List<CatalogItem> =
        playback.inProgress(limit).executeAsList().map { it.toItem() }

    /** Marks [id] watched or not. Either way it starts over next time. */
    fun setPlayed(id: MediaId, played: Boolean, nowMs: Long) = playback.setPlayed(id.value, if (played) 1 else 0, nowMs)

    // Video browsing. Flows re-emit when their tables change.

    fun movies(): Flow<List<Movie>> = media.movies().listFlow()

    fun shows(): Flow<List<Show>> = media.shows().listFlow()

    /** Movies and shows, newest first; a show is as new as its newest episode. */
    fun recentlyAddedVideos(limit: Long = 20): Flow<List<CatalogItem>> = media.recentlyAddedVideos(limit).listFlow()

    fun seasonsOf(show: MediaId): Flow<List<Season>> = media.seasonsOf(show.value).listFlow()

    fun episodesOf(show: MediaId, season: Int): Flow<List<Episode>> =
        media.episodesOf(season.toLong(), show.value).listFlow()

    /** Every episode of [show], by season and number. */
    fun episodesOf(show: MediaId): Flow<List<Episode>> = media.showEpisodes(show.value).listFlow()

    /** Movies not watched, and shows with an episode not watched. */
    fun unwatchedVideos(): Flow<List<CatalogItem>> = media.unwatchedVideos().listFlow()

    // TMDB matching.

    /** Movies and shows never matched, then misses last tried before [retryBeforeMs]. */
    fun videosToMatch(retryBeforeMs: Long): List<VideoItem> =
        media.videosToMatch(retryBeforeMs).executeAsList().map { it.toItem() as VideoItem }

    /** Episodes of matched shows never filled in, then misses last tried before [retryBeforeMs]. */
    fun episodesToMatch(retryBeforeMs: Long): List<EpisodeToMatch> = media.episodesToMatch(retryBeforeMs).executeAsList().mapNotNull {
        val show = it.show_tmdb_id ?: return@mapNotNull null
        EpisodeToMatch(MediaId(it.id), MediaId(requireNotNull(it.parent_id)), it.season_number?.toInt() ?: 0, it.number?.toInt() ?: 0, show)
    }

    /** Emits whenever the number of videos never matched changes, as a scan adds some. */
    fun unmatchedVideos(): Flow<Long> = media.unmatchedVideos().asFlow().mapToOne(Dispatchers.Default)

    /**
     * Saves what TMDB says about a movie, show or episode. Its title, year and overview then
     * survive rescans; [VideoMatch.year] of null keeps the file's.
     */
    fun saveVideoMatch(id: MediaId, match: VideoMatch, atMs: Long) {
        media.setVideoMatch(
            match.tmdbId, match.title, sortTitle(match.title), match.year?.toLong(), match.overview, match.posterUrl,
            match.backdropUrl, castColumn(match.cast), atMs, id.value,
        )
    }

    /** Records that TMDB was asked about [id] and had nothing. */
    fun saveNoVideoMatch(id: MediaId, atMs: Long) {
        media.setNoVideoMatch(atMs, id.value)
    }

    /** Saves TMDB's season [number] onto [show]'s season row; [VideoMatch.backdropUrl] and cast are unused. */
    fun saveSeasonMatch(show: MediaId, number: Int, match: VideoMatch, atMs: Long) {
        media.setSeasonMatch(match.tmdbId, match.title, sortTitle(match.title), match.overview, match.posterUrl, atMs, show.value, number.toLong())
    }

    /** Renames the show on [show]'s episode cards. */
    fun setShowTitleOfEpisodes(show: MediaId, title: String) {
        media.setShowTitleOfEpisodes(title, show.value)
    }

    /** Unfinished movies and episodes, last watched first. */
    fun continueWatching(limit: Long = 20): Flow<List<Playable>> = playback.continueWatching(limit).listFlow()

    /** Saved positions of every movie and episode. */
    fun videoProgress(): Flow<Map<MediaId, PlaybackProgress>> =
        playback.videoProgress().asFlow().mapToList(Dispatchers.Default).map { rows ->
            rows.associate { MediaId(it.item_id) to PlaybackProgress(it.position_ms, it.duration_ms, it.played != 0L, it.updated_at) }
        }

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
            SUBTITLE_SOURCE -> MediaSource.Subtitle(it.location)
            ONLINE_SUBTITLE_SOURCE -> MediaSource.Subtitle(it.location, online = true)
            else -> MediaSource.Remote(it.location)
        }
        StoredSource(source, it.size_bytes, it.pinned != 0L, it.added_at)
    }

    fun removeSource(id: MediaId, source: MediaSource) {
        val (kind, location) = source.columns()
        playback.removeSource(id.value, kind, location)
    }

    /** Paths of every downloaded subtitle a video still lists. */
    fun downloadedSubtitles(): Set<String> = playback.locationsOfKind(ONLINE_SUBTITLE_SOURCE).executeAsList().toSet()

    /** Replaces [id]'s sidecar subtitle sources with [paths]; downloaded ones stay. */
    fun setSubtitles(id: MediaId, paths: List<String>, nowMs: Long) = db.transaction {
        playback.removeSourcesOfKind(id.value, SUBTITLE_SOURCE)
        paths.forEach { addSource(id, StoredSource(MediaSource.Subtitle(it), null, pinned = false, nowMs)) }
    }

    // Music browsing, limited to what has a source to play. Flows re-emit when their tables change.

    /** One without a photo shows the cover of their newest album, or of a track. */
    fun artists(): Flow<List<Artist>> = combine(
        artistsWithoutCovers(),
        media.artistCovers().asFlow().mapToList(Dispatchers.Default),
    ) { artists, rows ->
        val covers = HashMap<String, String>()
        rows.forEach { (artist, url) -> covers.putIfAbsent(artist, url) }
        artists.map { if (it.artworkUrl == null) it.copy(artworkUrl = covers[it.id.value]) else it }
    }

    /** Artists with only their own photo, if they have one. */
    fun artistsWithoutCovers(): Flow<List<Artist>> = live { media.playableArtists(it) }

    fun setArtwork(id: MediaId, url: String?) = media.setArtwork(url, id.value)

    fun albums(): Flow<List<Album>> = live { media.playableAlbums(it) }

    fun tracks(): Flow<List<Track>> = live { media.playableTracks(it) }

    fun albumsBy(artist: MediaId): Flow<List<Album>> = live { media.albumsByArtist(artist.value, it) }

    fun tracksBy(artist: MediaId): Flow<List<Track>> = live { media.tracksByArtist(artist.value, it) }

    fun tracksOf(album: MediaId): Flow<List<Track>> = media.children(album.value).listFlow()

    /** The album's tracks that can play now. */
    fun playableTracksOf(album: MediaId): Flow<List<Track>> = live { media.playableChildren(album.value, it) }

    fun hasPlayableTrack(album: MediaId): Boolean = media.hasPlayableTrack(album.value, streamsArg).executeAsOne() > 0

    fun genres(): Flow<List<Genre>> = _streams.flatMapLatest { s ->
        media.genres(if (s) 1L else 0L).asFlow().mapToList(Dispatchers.Default)
    }.map { rows -> rows.map { Genre(it.genre, it.tracks) } }

    fun tracksIn(genre: String): Flow<List<Track>> = live { media.tracksByGenre(genre, it) }

    /** Music by default: episodes have Listen's own rows. */
    fun recentlyPlayedFlow(limit: Long = 20, kinds: Set<MediaKind> = setOf(MediaKind.Music)): Flow<List<CatalogItem>> =
        live { playback.recentlyPlayed(kinds.flatMap(::rowKindsOf), it, limit) }

    fun mostPlayed(kind: MediaKind, limit: Long = 20): Flow<List<CatalogItem>> {
        val rowKind = rowKindsOf(kind).last()
        return live { playback.mostPlayed(rowKind, it, limit) }
    }

    // Likes and playlists.

    fun setLiked(id: MediaId, liked: Boolean, nowMs: Long) = db.transaction {
        if (liked) {
            collection.like(id.value, nowMs)
            media.engage(id.value)
        } else {
            collection.unlike(id.value)
        }
    }

    fun isLiked(id: MediaId): Flow<Boolean> =
        collection.isLiked(id.value).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    /** With [playableOnly] false, tracks that can't play now stay in, for the app to grey out. */
    fun likedTracks(playableOnly: Boolean = false): Flow<List<Track>> =
        if (playableOnly) live { collection.likedPlayable(it) } else collection.likedTracks().listFlow()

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

    /** With [playableOnly] false, tracks that can't play now stay in, for the app to grey out. */
    fun playlistTracks(id: Long, playableOnly: Boolean = false): Flow<List<Track>> =
        if (playableOnly) live { collection.playlistPlayable(id, it) } else collection.playlistTracks(id).listFlow()

    /** Replaces the playlist's items, in this order. */
    fun setPlaylistItems(id: Long, items: List<MediaId>) = db.transaction {
        collection.clearPlaylist(id)
        items.forEachIndexed { position, item -> collection.insertPlaylistItem(id, position.toLong(), item.value) }
        items.forEach { media.engage(it.value) }
    }

    fun addToPlaylist(id: Long, items: List<MediaId>) = db.transaction {
        val start = collection.playlistTracks(id).executeAsList().size
        items.forEachIndexed { i, item -> collection.insertPlaylistItem(id, (start + i).toLong(), item.value) }
        items.forEach { media.engage(it.value) }
    }

    /** Keeps [collection] offline, or stops; it is an [OfflineKey]. */
    fun setKept(collection: String, kept: Boolean, nowMs: Long) {
        val queries = this.collection
        db.transaction {
            if (kept) {
                queries.keep(collection, nowMs)
                media.engage(collection)
            } else {
                queries.unkeep(collection)
            }
        }
    }

    fun isKept(collection: String): Flow<Boolean> =
        this.collection.isKept(collection).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    /** Tracks of every kept album and playlist. */
    fun keptTracks(): List<Track> = collection.keptTracks().executeAsList().map { it.toItem() as Track }

    // Folders and what the scanner saw in them.

    fun folders(): Flow<List<LibraryFolder>> = collection.folders().asFlow().mapToList(Dispatchers.Default)
        .map { rows -> rows.map { it.toFolder() } }

    fun folderList(): List<LibraryFolder> = collection.folders().executeAsList().map { it.toFolder() }

    /**
     * Saves [uri] as a [kind] folder unless it is, contains or sits inside a folder already added,
     * in any kind. [overlaps] tells whether two folder uris share files; equal uris always do.
     */
    fun addFolder(uri: String, kind: FolderKind, nowMs: Long, overlaps: (String, String) -> Boolean): AddFolderResult =
        db.transactionWithResult {
            val clash = collection.folders().executeAsList().firstOrNull { it.uri == uri || overlaps(it.uri, uri) }
            if (clash != null) {
                val existing = clash.toFolder()
                AddFolderResult.Overlaps(existing.uri, existing.kind)
            } else {
                collection.addFolder(uri, kind.column, nowMs)
                AddFolderResult.Added
            }
        }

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

    /**
     * Deletes local tracks, videos and book parts no file points at, then the albums, artists,
     * seasons, shows and books left empty.
     */
    fun pruneOrphans() = db.transaction {
        collection.orphanTracks().executeAsList().forEach { id ->
            media.deleteItem(id)
            playback.removeSourcesOf(id)
        }
        collection.emptyBooks().executeAsList().forEach {
            media.deleteItem(it)
            media.deleteChapters(it)
        }
        collection.emptyAlbums().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyArtists().executeAsList().forEach { media.deleteItem(it) }
        collection.emptySeasons().executeAsList().forEach { media.deleteItem(it) }
        collection.emptyShows().executeAsList().forEach { media.deleteItem(it) }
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

    /** True while any item streams from the torrent, so its link must stay. */
    fun hasTorrentSources(infoHash: String): Boolean = playback.torrentSourceCount(infoHash).executeAsOne() > 0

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

    // Discovery.

    /** Adds [s] unless it is suggested already or the library has the album. True when added. */
    fun suggest(s: SuggestedAlbum): Boolean = db.transactionWithResult {
        media.insertSuggestion(
            s.albumId.value, s.catalogId, s.origin.name.lowercase(), s.seedArtist.value, s.artistName, s.catalogArtistId,
            s.title, s.year?.toLong(), s.kind, s.coverUrl, s.score, s.state.name.lowercase(), s.checkedAtMs, s.createdAtMs,
        )
        media.changes().executeAsOne() > 0
    }

    fun suggestion(album: MediaId): SuggestedAlbum? = media.suggestion(album.value).executeAsOneOrNull()?.toSuggested()

    fun suggestions(state: SuggestionState): List<SuggestedAlbum> =
        media.suggestionsIn(state.name.lowercase()).executeAsList().map { it.toSuggested() }

    fun suggestions(): List<SuggestedAlbum> = media.allSuggestions().executeAsList().map { it.toSuggested() }

    fun setSuggestionState(album: MediaId, state: SuggestionState, checkedAtMs: Long) =
        media.setSuggestionState(state.name.lowercase(), checkedAtMs, album.value)

    fun setSuggestionScore(album: MediaId, score: Double) = media.setSuggestionScore(score, album.value)

    fun suggestionCounts(): Map<SuggestionState, Long> =
        media.suggestionCounts().executeAsList().associate { suggestionState(it.state) to it.n }

    /**
     * What the row may show, best first: verified since [freshSinceMs] while torrents play and
     * [streams] allows them, or on the device.
     */
    fun shownSuggestions(freshSinceMs: Long, streams: Boolean = true): List<SuggestedAlbum> =
        media.shownSuggestions(freshSinceMs, if (streams && _streams.value) 1L else 0L).executeAsList().map { it.toSuggested() }

    /** Albums the user has, as (artist line, title). */
    fun ownedAlbums(): List<Pair<String?, String>> = media.ownedAlbums().executeAsList().map { it.subtitle to it.title }

    /** Artists the user has music by, as (id, name). */
    fun ownedArtists(): List<Pair<MediaId, String>> = media.ownedArtists().executeAsList().map { MediaId(it.id) to it.title }

    /** Plays since [sinceMs], and every like, playlist entry and kept album, by artist. */
    fun artistSignals(sinceMs: Long): ArtistSignals {
        fun counts(rows: List<Pair<String?, Long>>) = rows.mapNotNull { (id, n) -> id?.let { MediaId(it) to n } }.toMap()
        return ArtistSignals(
            media.artistPlays(sinceMs).executeAsList()
                .mapNotNull { row -> row.artist_id?.let { MediaId(it) to row.played_at } }
                .groupBy({ it.first }, { it.second }),
            counts(media.artistLikes().executeAsList().map { it.artist_id to it.n }),
            counts(media.artistPlaylistEntries().executeAsList().map { it.artist_id to it.n }),
            counts(media.artistKeptAlbums().executeAsList().map { it.artist_id to it.n }),
        )
    }

    fun artistLink(artist: MediaId): ArtistLink? =
        media.artistLink(artist.value).executeAsOneOrNull()?.let { ArtistLink(it.mbid, it.catalog_id, it.checked_at) }

    fun saveArtistLink(artist: MediaId, link: ArtistLink) =
        media.saveArtistLink(Artist_link(artist.value, link.mbid, link.catalogId, link.checkedAtMs))

    private fun suggestionState(name: String) = SuggestionState.valueOf(name.replaceFirstChar(Char::uppercase))

    // Podcasts.

    /** Follows [podcast]; its episodes show in New episodes. */
    fun subscribe(podcast: MediaId, nowMs: Long) = podcasts.subscribe(podcast.value, nowMs)

    /** Stops following [podcast]. Episodes started or downloaded stay, for Continue listening. */
    fun unsubscribe(podcast: MediaId) = db.transaction {
        podcasts.unsubscribe(podcast.value)
        podcasts.forgettableEpisodes(podcast.value).executeAsList().forEach {
            media.deleteItem(it)
            playback.removeSourcesOf(it)
        }
    }

    fun isSubscribed(podcast: MediaId): Flow<Boolean> =
        podcasts.isSubscribed(podcast.value).asFlow().mapToOne(Dispatchers.Default).map { it > 0 }

    fun isSubscribedNow(podcast: MediaId): Boolean = podcasts.isSubscribed(podcast.value).executeAsOne() > 0

    /** Subscribed podcasts, by title. */
    fun subscriptions(): Flow<List<Podcast>> = podcasts.subscriptions().listFlow()

    fun subscriptionList(): List<Podcast> = podcasts.subscriptions().executeAsList().map { it.toItem() as Podcast }

    fun setRefreshed(podcast: MediaId, atMs: Long) = podcasts.setRefreshed(atMs, podcast.value)

    /** Unplayed episodes of subscribed podcasts published since [sinceMs], newest first. */
    fun newEpisodes(sinceMs: Long, limit: Long = 30): Flow<List<PodcastEpisode>> = podcasts.newEpisodes(sinceMs, limit).listFlow()

    /** [podcast]'s episodes, newest first, with their progress. Without their notes: [item] has those. */
    fun podcastEpisodes(podcast: MediaId): Flow<List<EpisodeRow>> =
        podcasts.episodesOf(podcast.value).asFlow().mapToList(Dispatchers.Default).map { rows ->
            rows.map {
                val episode = PodcastEpisode(
                    MediaId(it.id), it.title, MediaId(requireNotNull(it.parent_id)), it.published_at, it.enclosure_url,
                    it.duration_ms, it.artwork_url, it.parent_title,
                )
                val progress = it.progress_position?.let { position ->
                    PlaybackProgress(position, it.progress_duration, it.progress_played == 1L, it.progress_updated ?: 0)
                }
                EpisodeRow(episode, progress)
            }
        }

    /** Episodes and books started and not finished, most recent first. Books come without their chapters. */
    fun continueListening(limit: Long = 20): Flow<List<Playable>> =
        podcasts.continueListening(limit).asFlow().mapToList(Dispatchers.Default)
            .map { rows -> rows.map { it.toItem(chapters = false) as Playable } }

    /** Every book by title, with its progress and without its chapters: [item] has those. */
    fun books(): Flow<List<BookRow>> = media.booksWithProgress().asFlow().mapToList(Dispatchers.Default).map { rows ->
        rows.map {
            val book = Book(MediaId(it.id), it.title, it.subtitle, durationMs = it.duration_ms, artworkUrl = it.artwork_url)
            val progress = it.progress_position?.let { position ->
                PlaybackProgress(position, it.progress_duration, it.progress_played == 1L, it.progress_updated ?: 0)
            }
            BookRow(book, progress)
        }
    }

    /** Every downloaded episode, of any podcast. */
    fun downloadedEpisodeIds(): Flow<Set<MediaId>> =
        podcasts.downloadedEpisodeIds().asFlow().mapToList(Dispatchers.Default).map { ids -> ids.map(::MediaId).toSet() }

    /** [podcast]'s downloaded episodes and their files. */
    fun downloadedEpisodes(podcast: MediaId): Flow<Map<MediaId, String>> =
        podcasts.downloadedEpisodes(podcast.value).asFlow().mapToList(Dispatchers.Default)
            .map { rows -> rows.associate { MediaId(it.item_id) to it.location } }

    private fun Suggestion.toSuggested() = SuggestedAlbum(
        MediaId(album_id), catalog_id, SuggestionOrigin.valueOf(origin.replaceFirstChar(Char::uppercase)), MediaId(seed_artist),
        artist_name, catalog_artist_id, title, year?.toInt(), kind, cover_url, score, suggestionState(state), checked_at, created_at,
    )

    private fun <T : CatalogItem> live(query: (Long) -> Query<Item>): Flow<List<T>> =
        _streams.flatMapLatest { query(if (it) 1L else 0L).listFlow<T>() }

    private fun Resolution.toFinding() = Finding(state == "found", info_hash, checked_at, searchFailed = state == "failed")

    @Suppress("UNCHECKED_CAST")
    private fun <T : CatalogItem> Query<Item>.listFlow(): Flow<List<T>> =
        asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { it.toItem() as T } }

    private fun MediaSource.columns(): Triple<String, String, Long?> = when (this) {
        is MediaSource.UserFile -> Triple("user", path, null)
        is MediaSource.CachedFile -> Triple("cache", path, null)
        is MediaSource.TorrentFile -> Triple("torrent", infoHash, fileIndex.toLong())
        is MediaSource.Remote -> Triple(REMOTE_SOURCE, url, null)
        is MediaSource.Subtitle -> Triple(if (online) ONLINE_SUBTITLE_SOURCE else SUBTITLE_SOURCE, path, null)
    }

    /** A row as its item. A book's [chapters] are a query each, so lists that re-emit often skip them. */
    private fun Item.toItem(chapters: Boolean = true): CatalogItem {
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
            MOVIE -> Movie(
                id, title, year?.toInt(), overview, duration, artwork_url, VideoQuality.parse(genre),
                tmdb_id, poster_url, backdrop_url, castOf(cast_names),
            )
            SHOW -> Show(id, title, year?.toInt(), overview, artwork_url, tmdb_id, poster_url, backdrop_url, castOf(cast_names))
            SEASON -> Season(
                id, requireNotNull(parent), number?.toInt() ?: 0, title, artwork_url, overview, tmdb_id, poster_url, backdrop_url,
                castOf(cast_names),
            )
            EPISODE -> Episode(
                id, title, requireNotNull(parent), season_number?.toInt() ?: 0, number?.toInt() ?: 0, duration,
                artwork_url, parent_title, VideoQuality.parse(genre), overview, tmdb_id, poster_url, backdrop_url,
                castOf(cast_names),
            )
            PODCAST -> Podcast(id, title, subtitle, feed_url, artwork_url, overview)
            PODCAST_EPISODE -> PodcastEpisode(
                id, title, requireNotNull(parent), published_at, enclosure_url, duration, artwork_url, parent_title, overview,
            )
            BOOK -> Book(
                id, title, subtitle,
                if (chapters) media.chapters(id.value).executeAsList().map { Chapter(it.title, it.start_ms) } else emptyList(),
                duration, artwork_url, overview,
            )
            BOOK_PART -> BookPart(
                id, title, requireNotNull(parent), parent_title, subtitle, number?.toInt() ?: 0, duration, artwork_url,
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
        const val BOOK_PART = "book_part"
        const val SUBTITLE_SOURCE = "subtitle"
        const val ONLINE_SUBTITLE_SOURCE = "subtitle_online"
        const val REMOTE_SOURCE = "remote"
        val SPOKEN_AND_MUSIC = setOf(MediaKind.Music, MediaKind.Podcast, MediaKind.Audiobook)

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

        // Names hold no newlines, so one column keeps the list in order.
        fun castOf(names: String?): List<String> = names?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

        fun castColumn(cast: List<String>): String? =
            cast.map { it.replace('\n', ' ').trim() }.filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { null }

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
            ): Item {
                val video = this as? VideoItem
                return Item(
                    id.value, kind, title, subtitle, subtitleId?.value, parent?.value, parentTitle, sort,
                    number?.toLong(), disc?.toLong(), season?.toLong(), year?.toLong(), genre, duration, artworkUrl,
                    overview, feed, enclosure, published, nowMs,
                    video?.tmdbId, video?.posterUrl, video?.backdropUrl, video?.cast?.let(::castColumn), null,
                )
            }
            return when (this) {
                is Artist -> row(ARTIST)
                is Album -> row(ALBUM, subtitle = artistName, subtitleId = artistId, parent = artistId, year = year)
                is Track -> row(
                    TRACK, subtitle = artistName, subtitleId = artistId, parent = albumId, parentTitle = albumTitle,
                    number = trackNumber, disc = discNumber, genre = genre, duration = durationMs,
                )
                is Movie -> row(MOVIE, year = year, duration = durationMs, overview = overview, genre = quality?.token())
                is Show -> row(SHOW, year = year, overview = overview)
                is Season -> row(SEASON, parent = showId, number = number, overview = overview)
                is Episode -> row(
                    EPISODE, parent = showId, parentTitle = showTitle, number = episodeNumber, season = seasonNumber,
                    duration = durationMs, genre = quality?.token(), overview = overview,
                )
                is Podcast -> row(PODCAST, subtitle = author, feed = feedUrl, overview = overview)
                is PodcastEpisode -> row(
                    PODCAST_EPISODE, parent = podcastId, parentTitle = podcastTitle, duration = durationMs,
                    enclosure = enclosureUrl, published = publishedAtMs, overview = overview,
                )
                is Book -> row(BOOK, subtitle = author, duration = durationMs, overview = overview)
                is BookPart -> row(
                    BOOK_PART, subtitle = author, parent = bookId, parentTitle = bookTitle, number = number, duration = durationMs,
                )
            }
        }
    }
}
