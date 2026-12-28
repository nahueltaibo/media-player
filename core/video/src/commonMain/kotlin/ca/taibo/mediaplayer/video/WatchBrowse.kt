package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogKeyException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaKind
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.VideoItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/** A movie or show in Watch search or Trending. */
sealed interface WatchEntry {
    val title: String
    val year: Int?
    val posterUrl: String?

    /** In the library: it opens the library's page. [item] is a [Movie] or a [Show]. */
    data class Local(val item: VideoItem) : WatchEntry {
        override val title get() = item.title
        override val year get() = (item as? Movie)?.year ?: (item as? Show)?.year
        override val posterUrl get() = item.posterUrl
    }

    /** Only in TMDB. */
    data class Catalog(val hit: VideoHit) : WatchEntry {
        override val title get() = hit.title
        override val year get() = hit.year
        override val posterUrl get() = hit.posterUrl
    }
}

/**
 * Search results. [pending] while TMDB hasn't answered yet; [catalogError] says why its results
 * are missing, null when it answered or wasn't asked. [noKey] when TMDB wasn't asked because
 * there is no key, so only the library was searched.
 */
data class WatchResults(
    val entries: List<WatchEntry>,
    val catalogError: String? = null,
    val pending: Boolean = false,
    val noKey: Boolean = false,
)

/** A catalog movie's page, with the library's copy when it has one. */
data class CatalogMoviePage(val detail: MovieDetail, val local: Movie?)

/** A catalog show's page, with the library's copy when it has one. */
data class CatalogShowPage(val detail: ShowDetail, val local: Show?)

/**
 * One row of a show page's season: TMDB's episode, the library's, or both. Only rows with
 * [local] play until streaming can resolve the rest.
 */
data class EpisodeEntry(
    val number: Int,
    val title: String,
    val overview: String?,
    val stillUrl: String?,
    val runtimeMin: Int?,
    val local: Episode?,
)

/**
 * Watch search and Trending: the library first, so search works offline, then TMDB.
 * Calls block on the network, so call them from a background dispatcher.
 */
class WatchBrowse(
    private val library: MediaLibrary,
    /** Null while there is no key. */
    private val catalog: () -> VideoCatalog?,
    /** Told whether TMDB took the key, as [TmdbAccess.reportKey] wants. */
    private val onKey: (accepted: Boolean) -> Unit = {},
) {
    /**
     * Library movies and shows matching [query] at once, then with TMDB's added once it answers.
     * Fails with [CatalogSupersededException] when a newer search replaced this one.
     */
    fun search(query: String): Flow<WatchResults> = flow {
        val local = localMatches(query)
        val tmdb = catalog()
        if (tmdb == null) {
            emit(WatchResults(local, noKey = true))
            return@flow
        }
        emit(WatchResults(local, pending = true))
        val hits = try {
            tmdb.searchVideos(query)
        } catch (e: CatalogSupersededException) {
            throw e
        } catch (_: CatalogRefusedException) {
            emptyList()
        } catch (e: CatalogException) {
            if (e is CatalogKeyException) onKey(false)
            emit(WatchResults(local, e.message ?: "TMDB can't be reached."))
            return@flow
        }
        onKey(true)
        emit(WatchResults(merge(local, hits, libraryByTmdb())))
    }

    /**
     * This week's most watched, movies and shows in turn; empty without a key.
     * Throws [CatalogException] when both lists fail.
     */
    suspend fun trending(): List<WatchEntry> {
        val tmdb = catalog() ?: return emptyList()
        val lists = VideoKind.entries.map { kind -> runCatching { tmdb.trending(kind) } }
        if (lists.any { it.exceptionOrNull() is CatalogKeyException }) onKey(false)
        if (lists.all { it.isFailure }) throw lists.first().exceptionOrNull()!!
        onKey(true)
        val owned = libraryByTmdb()
        return interleave(lists.map { it.getOrDefault(emptyList()) }).map { hit -> entryOf(hit, owned) }
    }

    /** [hits] with the library's own movie or show for each it has. */
    suspend fun entriesFor(hits: List<VideoHit>): List<WatchEntry> {
        val owned = libraryByTmdb()
        return hits.map { entryOf(it, owned) }
    }

    /** The library's movie or show for TMDB's [id], if it has one. */
    suspend fun localFor(kind: VideoKind, id: Long): VideoItem? = libraryByTmdb()[kind to id]

    suspend fun movie(id: Long): CatalogMoviePage {
        val detail = needCatalog().movie(id)
        return CatalogMoviePage(detail, localFor(VideoKind.Movie, id) as? Movie)
    }

    suspend fun show(id: Long): CatalogShowPage {
        val detail = needCatalog().show(id)
        return CatalogShowPage(detail, localFor(VideoKind.Show, id) as? Show)
    }

    fun season(showId: Long, number: Int): SeasonDetail = needCatalog().season(showId, number)

    private fun needCatalog() = catalog() ?: throw CatalogException("Add a TMDB key in Settings to browse movies and shows.")

    private suspend fun localMatches(query: String): List<WatchEntry> {
        val found = library.search(query, setOf(MediaKind.Video), limit = LOCAL_LIMIT)
        // An episode or season match stands for its show.
        val items = found.mapNotNull { item ->
            when (item) {
                is Movie, is Show -> item
                is Episode -> library.item(item.showId) as? Show
                is Season -> library.item(item.showId) as? Show
                else -> null
            }
        }
        return items.distinctBy { it.id }.map { WatchEntry.Local(it) }
    }

    private suspend fun libraryByTmdb(): Map<Pair<VideoKind, Long>, VideoItem> {
        val movies = library.movies().first().mapNotNull { m -> m.tmdbId?.let { (VideoKind.Movie to it) to m } }
        val shows = library.shows().first().mapNotNull { s -> s.tmdbId?.let { (VideoKind.Show to it) to s } }
        return (movies + shows).toMap()
    }

    companion object {
        private const val LOCAL_LIMIT = 50L

        /**
         * [local] first, then the other hits not already listed, by TMDB id within their kind.
         * A hit the library owns under a title the search missed still comes before TMDB's own.
         */
        fun merge(local: List<WatchEntry>, hits: List<VideoHit>, owned: Map<Pair<VideoKind, Long>, VideoItem>): List<WatchEntry> {
            val seen = local.mapNotNull { (it as? WatchEntry.Local)?.item?.let(::keyOf) }.toMutableSet()
            val more = hits.filter { seen.add(it.kind to it.id) }.map { entryOf(it, owned) }
            return local + more.sortedBy { it is WatchEntry.Catalog }
        }

        fun entryOf(hit: VideoHit, owned: Map<Pair<VideoKind, Long>, VideoItem>): WatchEntry =
            owned[hit.kind to hit.id]?.let { WatchEntry.Local(it) } ?: WatchEntry.Catalog(hit)

        /** Takes one from each list in turn until all run out. */
        fun <T> interleave(lists: List<List<T>>): List<T> {
            val longest = lists.maxOfOrNull { it.size } ?: 0
            return (0 until longest).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
        }

        private fun keyOf(item: VideoItem): Pair<VideoKind, Long>? {
            val id = item.tmdbId ?: return null
            return when (item) {
                is Movie -> VideoKind.Movie to id
                is Show -> VideoKind.Show to id
                else -> null
            }
        }

        /**
         * A season's rows: TMDB's episodes in order, each with the library's file when it has
         * that number, then the library's episodes left over, such as ones TMDB doesn't list.
         */
        fun seasonEntries(local: List<Episode>, tmdb: SeasonDetail?): List<EpisodeEntry> {
            val byNumber = local.associateBy { it.episodeNumber }
            val listed = tmdb?.episodes.orEmpty().map { d -> entryOf(d, byNumber[d.number]) }
            val attached = listed.mapNotNull { it.local }.toSet()
            val extra = local.filter { it !in attached }.sortedBy { it.episodeNumber }.map { e ->
                EpisodeEntry(e.episodeNumber, e.title, e.overview, e.backdropUrl ?: e.artworkUrl, e.durationMs?.let { (it / 60_000).toInt() }, e)
            }
            return listed + extra
        }

        private fun entryOf(d: EpisodeDetail, local: Episode?) = EpisodeEntry(
            d.number, d.title.ifBlank { local?.title.orEmpty() }, d.overview ?: local?.overview,
            d.stillUrl ?: local?.backdropUrl ?: local?.artworkUrl, d.runtimeMin ?: local?.durationMs?.let { (it / 60_000).toInt() }, local,
        )

        /** Season numbers from the library and TMDB together, specials last. */
        fun seasonNumbers(local: Collection<Int>, tmdb: ShowDetail?): List<Int> =
            (local + tmdb?.seasons.orEmpty().filter { it.episodeCount > 0 || it.number in local }.map { it.number })
                .distinct().sortedWith(compareBy<Int> { it == 0 }.thenBy { it })
    }
}
