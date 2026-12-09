package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.db.EpisodeToMatch
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.VideoMatch
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogKeyException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.streaming.TmdbIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Matches local movies and shows to TMDB in the background, then fills in their seasons and
 * episodes. TMDB movies and episodes downloaded onto the device or part watched get library items
 * first, under their show, so Watch lists them by name and Continue watching can list them. Lookups run one at a time and the
 * catalog caches every answer, so a big first scan stays inside TMDB's rate limit. While TMDB can't be reached the library keeps the file names
 * and frames, and matching tries again after [retryMs] or the next change.
 */
class VideoMatcher(
    private val library: MediaLibrary,
    /** Null while there is no key. Asked before every pass, so a new key takes effect. */
    private val catalog: () -> VideoCatalog?,
    private val now: () -> Long,
    /** Emits when matching should run again at once, as when the key changes. */
    private val wake: Flow<Unit> = emptyFlow(),
    private val retryMs: Long = 15 * 60_000L,
    /** Told whether TMDB took the key after each pass that asked it something. */
    private val onKey: (accepted: Boolean) -> Unit = {},
) {
    enum class Outcome { Done, NoCatalog, Unreachable, KeyRefused }

    fun follow(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        merge(library.unmatchedVideos().map { }, library.undescribedVideoCount().map { }, wake).conflate().collect {
            while (matchPending().also(::report).let { it == Outcome.Unreachable || it == Outcome.KeyRefused }) {
                withTimeoutOrNull(retryMs) { wake.first() }
            }
        }
    }

    private fun report(outcome: Outcome) {
        if (outcome == Outcome.Done || outcome == Outcome.KeyRefused) onKey(outcome == Outcome.Done)
    }

    /** One pass over everything not matched yet. Blocks on the network. */
    suspend fun matchPending(): Outcome {
        val tmdb = catalog() ?: return Outcome.NoCatalog
        // A query TMDB refuses or an id it doesn't know is a miss for that item alone. A refused
        // key stops the pass; any other failure is skipped, and several in a row mean TMDB is out of reach.
        var failures = 0
        var keyRefused = false
        suspend fun attempt(miss: () -> Unit, block: suspend () -> Unit): Boolean {
            currentCoroutineContext().ensureActive()
            try {
                block()
                failures = 0
            } catch (_: CatalogKeyException) {
                keyRefused = true
            } catch (_: CatalogRefusedException) {
                miss()
                failures = 0
            } catch (_: CatalogException) {
                failures++
            }
            return !keyRefused && failures < MAX_FAILURES
        }
        fun stopped() = if (keyRefused) Outcome.KeyRefused else Outcome.Unreachable
        // An id TMDB doesn't know stays without an item; it is asked again on the next change.
        for (id in library.undescribedVideos()) {
            if (!attempt({}) { describe(tmdb, id) }) return stopped()
        }
        for (item in library.videosToMatch(now() - RETRY_MISSES_MS)) {
            val miss = { library.saveNoVideoMatch(item.id, now()) }
            val going = when (item) {
                is Movie -> attempt(miss) { matchMovie(tmdb, item) }
                is Show -> attempt(miss) { matchShow(tmdb, item) }
                else -> true
            }
            if (!going) return stopped()
        }
        val episodes = library.episodesToMatch(now() - RETRY_MISSES_MS).groupBy { it.showTmdbId to it.season }
        for ((key, list) in episodes) {
            val miss = { list.forEach { library.saveNoVideoMatch(it.id, now()) } }
            if (!attempt(miss) { fillSeason(tmdb, key.first, key.second, list) }) return stopped()
        }
        return if (failures > 0) Outcome.Unreachable else Outcome.Done
    }

    /**
     * Adds TMDB movie or episode [id], downloaded or part watched, to the library. An episode comes under its show
     * and season, named "Episode 3" until the season pass below fills in its title and still.
     */
    private fun describe(tmdb: VideoCatalog, id: MediaId) {
        val target = TmdbIds.targetOf(id) ?: return
        val tmdbId = target.tmdbId ?: return
        val season = target.season
        val number = target.episode
        if (season == null || number == null) {
            val d = tmdb.movie(tmdbId)
            val stamp = now()
            library.batch {
                library.upsert(TmdbIds.movieItem(d), stamp)
                library.saveVideoMatch(id, VideoMatch(d.id, d.title, d.year, d.overview, d.posterUrl, d.backdropUrl, d.cast.map { it.name }), stamp)
            }
            return
        }
        val showId = TmdbIds.show(tmdbId)
        val show = library.item(showId) as? Show ?: run {
            val d = tmdb.show(tmdbId)
            val stamp = now()
            val made = Show(showId, d.title, d.year, d.overview, tmdbId = d.id, posterUrl = d.posterUrl, backdropUrl = d.backdropUrl)
            library.batch {
                library.upsert(made, stamp)
                library.saveVideoMatch(showId, VideoMatch(d.id, d.title, d.year, d.overview, d.posterUrl, d.backdropUrl, d.cast.map { it.name }), stamp)
            }
            made
        }
        val stamp = now()
        library.batch {
            val seasonId = TmdbIds.season(tmdbId, season)
            if (library.item(seasonId) == null) library.upsert(Season(seasonId, showId, season), stamp)
            // The show's backdrop stands in until TMDB's still for the episode arrives.
            library.upsert(
                Episode(
                    id, "Episode $number", showId, season, number,
                    artworkUrl = show.backdropUrl ?: show.posterUrl, showTitle = show.title,
                ),
                stamp,
            )
        }
    }

    private fun matchMovie(tmdb: VideoCatalog, movie: Movie) {
        val pick = pick(movie.title, movie.year) { t, y -> tmdb.lookupMovies(t, y) }.firstOrNull()
        if (pick == null) return library.saveNoVideoMatch(movie.id, now())
        val d = tmdb.movie(pick.id)
        library.saveVideoMatch(
            movie.id,
            VideoMatch(d.id, d.title, d.year, d.overview, d.posterUrl, d.backdropUrl, d.cast.map { it.name }),
            now(),
        )
    }

    private suspend fun matchShow(tmdb: VideoCatalog, show: Show) {
        val candidates = pick(show.title, show.year) { t, y -> tmdb.lookupShows(t, y) }
        if (candidates.isEmpty()) return library.saveNoVideoMatch(show.id, now())
        val local = library.episodesOf(show.id).first()
            .groupBy { it.seasonNumber }.mapValues { (_, eps) -> eps.maxOf { it.episodeNumber } }
        // A year names one show; without it, the episodes on disk must fit TMDB's seasons.
        val fetched = mutableListOf<ShowDetail>()
        val d = candidates.take(if (show.year == null) MAX_DETAILS else 1)
            .firstNotNullOfOrNull { c -> tmdb.show(c.id).also { fetched += it }.takeIf { fits(it, local) } }
            ?: fetched.first()
        library.saveVideoMatch(
            show.id,
            VideoMatch(d.id, d.title, d.year, d.overview, d.posterUrl, d.backdropUrl, d.cast.map { it.name }),
            now(),
        )
        library.setShowTitleOfEpisodes(show.id, d.title)
    }

    private fun fillSeason(tmdb: VideoCatalog, showTmdbId: Long, number: Int, episodes: List<EpisodeToMatch>) {
        val listed = tmdb.show(showTmdbId).seasons.any { it.number == number }
        val season = if (listed) tmdb.season(showTmdbId, number) else null
        val stamp = now()
        for (e in episodes) {
            val d = season?.episodes?.firstOrNull { it.number == e.number }
            if (d == null) {
                library.saveNoVideoMatch(e.id, stamp)
            } else {
                library.saveVideoMatch(
                    e.id, VideoMatch(d.id, d.title, null, d.overview, null, d.stillUrl, d.guestStars.map { it.name }), stamp,
                )
            }
        }
        if (season != null) {
            for (show in episodes.map { it.showId }.distinct()) {
                library.saveSeasonMatch(show, number, VideoMatch(season.id, season.title, overview = season.overview, posterUrl = season.posterUrl), stamp)
            }
        }
    }

    internal companion object {
        const val MAX_FAILURES = 3
        const val MAX_DETAILS = 3
        const val RETRY_MISSES_MS = 14 * 24 * 60 * 60_000L

        /**
         * Hits whose title fits [title], best first. With a [year], an exact year comes first and
         * a year off by one (release dates differ by country) still counts; when the search
         * filtered by year finds nothing that fits, an unfiltered one is tried.
         */
        fun pick(title: String, year: Int?, search: (String, Int?) -> List<VideoHit>): List<VideoHit> {
            val query = title.take(200)
            if (normalized(query).isEmpty()) return emptyList()
            val dated = year?.let { candidates(title, it, search(query, it)) }.orEmpty()
            return dated.ifEmpty { candidates(title, year, search(query, null)) }
        }

        fun candidates(title: String, year: Int?, hits: List<VideoHit>): List<VideoHit> = hits
            .map { it to fit(title, it) }
            .filter { (hit, fit) ->
                val yearOk = year == null || hit.year?.let { abs(it - year) <= 1 } == true
                // A title that only contains the other, as "Star Wars" in "Star Wars Episode IV", needs the exact year.
                fit == 2 && yearOk || fit == 1 && year != null && hit.year == year
            }
            .sortedWith(compareByDescending<Pair<VideoHit, Int>> { it.second }.thenByDescending { year != null && it.first.year == year })
            .map { it.first }

        /** 2 when the titles are the same, ignoring case and punctuation; 1 when one holds the other; else 0. */
        fun fit(title: String, hit: VideoHit): Int {
            val mine = normalized(title)
            val theirs = listOfNotNull(hit.title, hit.originalTitle).map(::normalized)
            return when {
                mine in theirs -> 2
                mine.length >= 4 && theirs.any { it.length >= 4 && (it in mine || mine in it) } -> 1
                else -> 0
            }
        }

        fun normalized(title: String) = title.lowercase().replace("&", "and").filter(Char::isLetterOrDigit)

        /** Whether every season on disk exists on TMDB with at least as many episodes. */
        fun fits(show: ShowDetail, local: Map<Int, Int>): Boolean = local.all { (season, last) ->
            show.seasons.any { it.number == season && it.episodeCount >= last }
        }
    }
}
