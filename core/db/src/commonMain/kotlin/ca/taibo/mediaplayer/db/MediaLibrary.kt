package ca.taibo.mediaplayer.db

import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import app.cash.sqldelight.coroutines.mapToOneOrNull
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/** Saved playback position of one item. */
data class PlaybackProgress(val positionMs: Long, val durationMs: Long?, val played: Boolean, val updatedAtMs: Long)

/** A source of an item's bytes, with what the cache needs to decide what to evict. */
data class StoredSource(val source: MediaSource, val sizeBytes: Long?, val pinned: Boolean, val addedAtMs: Long)

/** A genre as tagged on local tracks, with how many tracks carry it. */
data class Genre(val name: String, val tracks: Long)

/** [playable] counts the [items] that can play now; the rest show greyed out. */
data class PlaylistSummary(val id: Long, val name: String, val items: Long, val playable: Long = items)

/** A folder the user picked, and the kind of media read from it. */
data class LibraryFolder(val uri: String, val kind: FolderKind)

sealed interface AddFolderResult {
    data object Added : AddFolderResult

    /** Nothing was saved: the folder is, contains or sits inside [existingUri], a [existingKind] folder. */
    data class Overlaps(val existingUri: String, val existingKind: FolderKind) : AddFolderResult
}

internal val FolderKind.column get() = name.lowercase()

internal fun Folder.toFolder() = LibraryFolder(uri, FolderKind.entries.first { it.column == kind })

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

    fun book(id: MediaId) = id.value

    fun playlist(id: Long) = "playlist:$id"

    /** A track, movie or episode kept on its own. */
    fun item(id: MediaId) = id.value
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

/** A book with how far it was played, for the Books grid. Its chapters aren't loaded. */
data class BookRow(val book: Book, val progress: PlaybackProgress?)

/** A cached file, with when it was last played, or cached if never. */
data class CacheEntry(val itemId: MediaId, val path: String, val sizeBytes: Long, val pinned: Boolean, val lastUsedMs: Long)

/** The local library: every catalog item the app knows, where its bytes are, and what was played. */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaLibrary private constructor(private val rows: LibraryRows) :
    ProgressStore by SqlProgress(rows),
    SourceStore by SqlSources(rows),
    CollectionStore by SqlCollections(rows),
    FolderStore by SqlFolders(rows),
    QueueStore by SqlQueue(rows),
    SettingsStore by SqlSettings(rows),
    TorrentStore by SqlTorrents(rows),
    DiscoveryStore by SqlDiscovery(rows),
    ServerStore by SqlServer(rows) {
    constructor(db: MediaDatabase) : this(LibraryRows(db))

    private val db get() = rows.db
    private val media get() = db.mediaQueries
    private val playback get() = db.playbackQueries

    private val _streams get() = rows.streams

    /** Whether torrents can play now. While false, browsing lists only files on the device. */
    val streams: StateFlow<Boolean> = _streams.asStateFlow()

    fun setStreams(on: Boolean) {
        _streams.value = on
    }

    private val streamsArg get() = rows.streamsArg

    private fun Item.toItem(chapters: Boolean = true): CatalogItem = rows.toItem(this, chapters)

    private fun <T : CatalogItem> Query<Item>.listFlow(): Flow<List<T>> = rows.listFlow(this)

    private fun <T : CatalogItem> live(query: (Long) -> Query<Item>): Flow<List<T>> = rows.live(query)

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

    /** [item], again whenever its row or a book's chapters change, as a measured part length moves them. */
    fun itemFlow(id: MediaId): Flow<CatalogItem?> = combine(
        media.item(id.value).asFlow().mapToOneOrNull(Dispatchers.Default),
        media.chapters(id.value).asFlow().mapToList(Dispatchers.Default),
    ) { row, _ -> row?.toItem() }

    /** An album's tracks, a show's seasons and episodes or a book's parts, in order. */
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

    /** Of [kinds], most recent first. */
    fun recentlyPlayed(limit: Long = 20, kinds: Set<MediaKind> = SPOKEN_AND_MUSIC): List<CatalogItem> =
        playback.recentlyPlayed(kinds.flatMap(::rowKindsOf), streamsArg, limit).executeAsList().map { it.toItem() }

    /** Unfinished items with a saved position, newest first. */
    fun inProgress(limit: Long = 20): List<CatalogItem> =
        playback.inProgress(limit).executeAsList().map { it.toItem() }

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

    // Open Library matching.

    /** Local books missing a cover or description never matched, then those last tried before [retryBeforeMs]. */
    fun booksToMatch(retryBeforeMs: Long): List<Book> =
        media.booksToMatch(retryBeforeMs).executeAsList().map { it.toItem(chapters = false) as Book }

    /** Emits whenever the number of local books never matched changes, as a scan adds some. */
    fun unmatchedBooks(): Flow<Long> = media.unmatchedBooks().asFlow().mapToOne(Dispatchers.Default)

    /**
     * Saves what Open Library has for a local book: [coverUrl] and [overview] fill only what it
     * lacks, and null for both records a miss. Either way it isn't asked again until it ages.
     */
    fun saveBookMatch(id: MediaId, coverUrl: String?, overview: String?, atMs: Long) {
        media.setBookMatch(coverUrl, overview, atMs, id.value)
    }

    /** Unfinished movies and episodes, last watched first. */
    fun continueWatching(limit: Long = 20): Flow<List<Playable>> = playback.continueWatching(limit).listFlow()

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

    /** Runs [block] in one transaction, so a scan's many writes notify observers once. */
    fun batch(block: () -> Unit) = db.transaction { block() }

    /** Books started and not finished, most recent first, without their chapters. */
    fun continueListening(limit: Long = 20): Flow<List<Book>> =
        playback.continueListening(limit).asFlow().mapToList(Dispatchers.Default)
            .map { rows -> rows.map { it.toItem(chapters = false) as Book } }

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

    internal companion object {
        const val ARTIST = "artist"
        const val ALBUM = "album"
        const val TRACK = "track"
        const val MOVIE = "movie"
        const val SHOW = "show"
        const val SEASON = "season"
        const val EPISODE = "episode"
        const val BOOK = "book"
        const val BOOK_PART = "book_part"
        const val SUBTITLE_SOURCE = "subtitle"
        const val ONLINE_SUBTITLE_SOURCE = "subtitle_online"
        val SPOKEN_AND_MUSIC = setOf(MediaKind.Music, MediaKind.Audiobook)

        fun rowKindsOf(kind: MediaKind) = when (kind) {
            MediaKind.Music -> listOf(ARTIST, ALBUM, TRACK)
            MediaKind.Video -> listOf(MOVIE, SHOW, SEASON, EPISODE)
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
                sort: String = sortTitle(title),
            ): Item {
                val video = this as? VideoItem
                return Item(
                    id.value, kind, title, subtitle, subtitleId?.value, parent?.value, parentTitle, sort,
                    number?.toLong(), disc?.toLong(), season?.toLong(), year?.toLong(), genre, duration, artworkUrl,
                    // feed_url, enclosure_url and published_at stay from older versions, always empty now.
                    overview, null, null, null, nowMs,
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
                is Book -> row(BOOK, subtitle = author, year = year, duration = durationMs, overview = overview)
                is BookPart -> row(
                    BOOK_PART, subtitle = author, parent = bookId, parentTitle = bookTitle, number = number, duration = durationMs,
                )
            }
        }
    }
}
