package ca.taibo.mediaplayer.db

import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.ALBUM
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.ARTIST
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.BOOK
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.BOOK_PART
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.EPISODE
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.MOVIE
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.SEASON
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.SHOW
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.TRACK
import ca.taibo.mediaplayer.db.MediaLibrary.Companion.castOf
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Book
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Chapter
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.model.VideoQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/** What every store shares: the database, the streams switch and how rows become items. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class LibraryRows(val db: MediaDatabase) {
    val streams = MutableStateFlow(true)

    val streamsArg get() = if (streams.value) 1L else 0L

    private val media get() = db.mediaQueries

    /** Re-runs [query] whenever the streams switch flips. */
    fun <T : CatalogItem> live(query: (Long) -> Query<Item>): Flow<List<T>> =
        streams.flatMapLatest { listFlow<T>(query(if (it) 1L else 0L)) }

    @Suppress("UNCHECKED_CAST")
    fun <T : CatalogItem> listFlow(query: Query<Item>): Flow<List<T>> =
        query.asFlow().mapToList(Dispatchers.Default).map { rows -> rows.map { toItem(it) as T } }

    /** A row as its item. A book's [chapters] are a query each, so lists that re-emit often skip them. */
    fun toItem(row: Item, chapters: Boolean = true): CatalogItem = with(row) {
        val id = MediaId(id)
        val parent = parent_id?.let(::MediaId)
        val subtitleId = subtitle_id?.let(::MediaId)
        val duration = duration_ms
        when (kind) {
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
            BOOK -> Book(
                id, title, subtitle,
                if (chapters) media.chapters(id.value).executeAsList().map { Chapter(it.title, it.start_ms) } else emptyList(),
                duration, artwork_url, overview, year?.toInt(),
            )
            BOOK_PART -> BookPart(
                id, title, requireNotNull(parent), parent_title, subtitle, number?.toInt() ?: 0, duration, artwork_url,
            )
            else -> error("Unknown item kind '$kind' for $id")
        }
    }
}

/** A store's view of the database, with the row helpers under their short names. */
internal abstract class SqlStore(protected val rows: LibraryRows) {
    protected val db get() = rows.db
    protected val media get() = db.mediaQueries
    protected val playback get() = db.playbackQueries
    protected val collection get() = db.collectionQueries
    protected val queue get() = db.queueQueries
    protected val stream get() = db.streamQueries
    protected val settings get() = db.settingsQueries
    protected val server get() = db.serverQueries

    protected fun Item.toItem(chapters: Boolean = true): CatalogItem = rows.toItem(this, chapters)

    protected fun <T : CatalogItem> Query<Item>.listFlow(): Flow<List<T>> = rows.listFlow(this)

    protected fun <T : CatalogItem> live(query: (Long) -> Query<Item>): Flow<List<T>> = rows.live(query)
}
