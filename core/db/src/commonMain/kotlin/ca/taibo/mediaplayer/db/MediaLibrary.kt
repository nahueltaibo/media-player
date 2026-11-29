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

/** Saved playback position of one item. */
data class PlaybackProgress(val positionMs: Long, val durationMs: Long?, val played: Boolean, val updatedAtMs: Long)

/** A source of an item's bytes, with what the cache needs to decide what to evict. */
data class StoredSource(val source: MediaSource, val sizeBytes: Long?, val pinned: Boolean, val addedAtMs: Long)

/** The local library: every catalog item the app knows, where its bytes are, and what was played. */
class MediaLibrary(private val db: MediaDatabase) {
    private val media get() = db.mediaQueries
    private val playback get() = db.playbackQueries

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
