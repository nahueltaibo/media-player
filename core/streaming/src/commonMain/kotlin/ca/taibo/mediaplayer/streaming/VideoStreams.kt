package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.Finding
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.TorrentCandidate
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * Library ids for TMDB movies and episodes that stream with no file in the library. Their
 * sources, progress and cached files key on these, so they need no library item.
 */
object TmdbIds {
    fun movie(id: Long) = MediaId("tmdb:movie:$id")

    fun show(id: Long) = MediaId("tmdb:show:$id")

    /** Holds the season pack found for a season. */
    fun season(show: Long, season: Int) = MediaId("tmdb:season:$show:$season")

    fun episode(show: Long, season: Int, episode: Int) = MediaId("tmdb:episode:$show:$season:$episode")

    fun isVideo(id: MediaId) = targetOf(id) != null

    /** The id a TMDB movie or episode streams under; null without a TMDB id. */
    fun idOf(target: VideoTarget): MediaId? {
        val tmdb = target.tmdbId ?: return null
        val season = target.season
        val episode = target.episode
        return if (season != null && episode != null) episode(tmdb, season, episode) else movie(tmdb)
    }

    /** The movie or episode an id from [movie] or [episode] stands for. */
    fun targetOf(id: MediaId): VideoTarget? {
        val p = id.value.split(':')
        if (p.firstOrNull() != "tmdb") return null
        return when {
            p.size == 3 && p[1] == "movie" -> p[2].toLongOrNull()?.let { VideoTarget(it, null) }
            p.size == 5 && p[1] == "episode" -> {
                val show = p[2].toLongOrNull() ?: return null
                VideoTarget(show, null, p[3].toIntOrNull() ?: return null, p[4].toIntOrNull() ?: return null)
            }
            else -> null
        }
    }

    /** The episode after [id] in its season, for an id from [episode]. */
    fun nextEpisode(id: MediaId): MediaId? {
        val t = targetOf(id) ?: return null
        return episode(t.tmdbId ?: return null, t.season ?: return null, (t.episode ?: return null) + 1)
    }

    fun movieItem(d: MovieDetail) = Movie(
        movie(d.id), d.title, d.year, d.overview, d.runtimeMin?.let { it * 60_000L },
        tmdbId = d.id, posterUrl = d.posterUrl, backdropUrl = d.backdropUrl, cast = d.cast.map { it.name },
    )

    fun episodeItem(show: Long, showTitle: String, season: Int, number: Int, title: String, runtimeMin: Int?, overview: String?, stillUrl: String?) =
        Episode(
            episode(show, season, number), title, show(show), season, number,
            durationMs = runtimeMin?.let { it * 60_000L }, showTitle = showTitle, overview = overview, backdropUrl = stillUrl,
        )
}

/**
 * Finds torrents for TMDB movies and episodes, season packs before single episodes. A chosen pack
 * gives each episode it holds a source, so the next one needs no search.
 */
class StreamingVideoResolver(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val sources: SourceResolver,
    /** Null while there is no TMDB key. */
    private val catalog: () -> VideoCatalog?,
    private val now: () -> Long,
    /** False while background searches must wait, as off Wi-Fi or while streaming. */
    private val allowed: StateFlow<Boolean> = MutableStateFlow(true),
    /** Torrents playing or downloading, which background clean-up leaves. */
    private val busy: suspend () -> Set<String> = { emptySet() },
    private val log: (String) -> Unit = {},
    /** Drops an item's cached file once it moves to another torrent, so the new one plays. */
    private val evict: (MediaId) -> Unit = {},
    private val opening: CoroutineContext = Dispatchers.IO,
) : VideoResolver, StreamFallback {
    private val files = LibraryVideoResolver(library)
    private val lock = Mutex()
    private val state = Mutex()
    private val touched = mutableSetOf<String>()

    // Every badge check waiting or running: a user call cancels them all, not just the latest.
    private val backgrounds = mutableSetOf<Job>()

    @Volatile
    private var run: BackgroundRun? = null

    // Blocking engine calls run apart, so cancelling a background resolve frees the lock at once.
    private val detached = CoroutineScope(SupervisorJob() + opening)

    override val streams get() = true

    override fun known(target: VideoTarget): VideoAvailability? {
        if (target.local != null) return files.known(target)
        val id = idOf(target) ?: return null
        when (sources.playable(id)) {
            is PlaySource.Local -> return VideoAvailability.Downloaded
            is PlaySource.Stream, is PlaySource.Remote -> return VideoAvailability.ReadyToStream
            null -> Unit
        }
        return VideoAvailability.NotFound.takeIf { library.finding(id)?.found == false }
    }

    /** Searches season packs and movies only, so a page of episodes costs a search or two. */
    override suspend fun preResolve(target: VideoTarget): VideoAvailability? {
        known(target)?.let { return it }
        if (target.local != null || !allowed.value || !dueInBackground(target)) return null
        // Rows of one season queue up here; once the first finds the pack, the rest have nothing to do.
        inBackground { if (known(target) == null && dueInBackground(target)) search(target, background = true, fresh = false) }
        return known(target)
    }

    override suspend fun resolve(target: VideoTarget): VideoAvailability? {
        if (target.local != null) return files.known(target)
        val id = idOf(target) ?: return null
        return foreground {
            val started = now()
            if (sources.playable(id) == null && dueForPlay(id)) search(target, background = false, fresh = false)
            val result = known(target) ?: VideoAvailability.NotFound
            log("Resolved $id as $result in ${now() - started} ms")
            result
        }
    }

    override fun versions(target: VideoTarget): List<TorrentCandidate> {
        val id = idOf(target) ?: return emptyList()
        return library.candidates(id).ifEmpty { seasonOf(target)?.let(library::candidates).orEmpty() }
    }

    override suspend fun choose(target: VideoTarget, link: String): String? = foreground { chooseLocked(target, link) }

    override suspend fun retry(target: VideoTarget): VideoAvailability? = foreground {
        search(target, background = false, fresh = true)
        known(target)
    }

    /** Moves a stalled movie or episode to the next torrent that holds it. */
    override suspend fun replace(track: MediaId, stalledHash: String): Boolean {
        val target = TmdbIds.targetOf(track) ?: return false
        return foreground {
            val lists = listOfNotNull(track, seasonOf(target)).filter { library.candidates(it).isNotEmpty() }
            val key = lists.firstOrNull() ?: return@foreground false
            // On the season's list too, so the next episode doesn't pick the stalled pack again.
            for (list in lists) {
                library.candidates(list).filter { it.infoHash == stalledHash }
                    .forEach { library.saveCandidate(list, it.copy(state = CandidateState.Stalled)) }
            }
            val others = library.candidates(key).filter { it.state == CandidateState.Untried || it.state == CandidateState.Fits }
            tryCandidates(key, target, others)
        }
    }

    private fun idOf(target: VideoTarget) = TmdbIds.idOf(target)

    private fun seasonOf(target: VideoTarget): MediaId? {
        val tmdb = target.tmdbId ?: return null
        if (target.episode == null) return null
        return TmdbIds.season(tmdb, target.season ?: return null)
    }

    private fun dueForPlay(id: MediaId): Boolean {
        val finding = library.finding(id) ?: return true
        return finding.found || now() - finding.checkedAtMs > RETRY_FAILED_MS
    }

    // A season whose pack lacks this episode waits for Play to search the single episode.
    private fun dueInBackground(target: VideoTarget): Boolean {
        val key = seasonOf(target) ?: idOf(target) ?: return false
        val finding = library.finding(key) ?: return true
        if (finding.found) return false
        return now() - finding.checkedAtMs > if (finding.searchFailed) RETRY_FAILED_MS else RETRY_MISSING_MS
    }

    private suspend fun <T> foreground(block: suspend () -> T): T {
        state.withLock { backgrounds.toList() }.forEach { it.cancel() }
        return lock.withLock { block() }
    }

    private suspend fun inBackground(block: suspend () -> Unit) {
        val run = BackgroundRun(::release)
        try {
            coroutineScope {
                val job = async(start = CoroutineStart.LAZY) {
                    lock.withLock {
                        this@StreamingVideoResolver.run = run
                        try {
                            block()
                        } finally {
                            this@StreamingVideoResolver.run = null
                        }
                    }
                }
                state.withLock { backgrounds += job }
                job.start()
                try {
                    job.await()
                } catch (e: CancellationException) {
                    // Play cancelled it; this caller still answers from what is known.
                    ensureActive()
                } finally {
                    withContext(NonCancellable) { state.withLock { backgrounds -= job } }
                }
            }
        } finally {
            withContext(NonCancellable) { run.close().forEach { release(it) } }
        }
    }

    // Takes a background torrent out of the engine; its link stays, so Play adds it again.
    private suspend fun release(hash: String) {
        if (state.withLock { hash in touched } || inUse(hash)) return
        runCatching { streaming.remove(hash) }
    }

    // A failed check counts as in use: removing a playing torrent is the worse mistake.
    private suspend fun inUse(hash: String): Boolean = try {
        hash in busy()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        true
    }

    private suspend fun search(target: VideoTarget, background: Boolean, fresh: Boolean) {
        val tmdb = catalog() ?: return
        val show = target.tmdbId ?: return
        val season = target.season
        val episode = target.episode
        try {
            if (season == null || episode == null) searchMovie(tmdb, show) else searchEpisode(tmdb, show, season, episode, background, fresh)
        } catch (e: CatalogException) {
            log("TMDB didn't answer: ${e.message}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Search failed: $e")
        }
    }

    private suspend fun query(q: String): List<TorrentHit>? {
        run?.let { it.searches++ }
        val started = now()
        val hits = blocking { runCatching { streaming.search(q, music = false) }.getOrNull() }
        log("Search \"$q\": ${hits?.size ?: "failed"} in ${now() - started} ms")
        return hits
    }

    private suspend fun searchMovie(tmdb: VideoCatalog, tmdbId: Long) {
        val id = TmdbIds.movie(tmdbId)
        val d = blocking { tmdb.movie(tmdbId) }
        val year = d.year?.let { " $it" }.orEmpty()
        val titles = listOfNotNull(d.title, d.originalTitle?.takeIf { it != d.title })
        var hits: List<TorrentHit>? = null
        var ranked = emptyList<VideoReleases.Ranked>()
        for (title in titles) {
            val more = query(title + year) ?: continue
            hits = (hits.orEmpty() + more).distinctBy { it.link }
            ranked = VideoReleases.movies(hits, d.title, d.originalTitle, d.year, d.runtimeMin)
            if (ranked.isNotEmpty()) break
        }
        val candidates = saveRanked(id, ranked)
        if (tryCandidates(id, VideoTarget(tmdbId, null), candidates)) return
        library.saveFinding(id, Finding(false, null, now(), searchFailed = failed(hits, id)))
    }

    private suspend fun searchEpisode(tmdb: VideoCatalog, show: Long, season: Int, episode: Int, background: Boolean, fresh: Boolean) {
        val id = TmdbIds.episode(show, season, episode)
        val seasonKey = TmdbIds.season(show, season)
        val target = VideoTarget(show, null, season, episode)
        val d = blocking { tmdb.show(show) }
        val s = "S" + season.toString().padStart(2, '0')
        // A pack chosen already lacks this episode, or a recent search found none: only the single one can help.
        val seasonFinding = library.finding(seasonKey)
        val packKnown = !fresh && seasonFinding != null &&
            (seasonFinding.found || (!seasonFinding.searchFailed && now() - seasonFinding.checkedAtMs <= RETRY_MISSING_MS))
        val hits = mutableListOf<TorrentHit>()
        var answered = false
        fun ranked() = VideoReleases.episodes(hits.distinctBy { it.link }, d.title, d.year, season, episode)
        if (!packKnown) {
            for (q in listOf("${d.title} $s", "${d.title} Season $season")) {
                query(q)?.let {
                    hits += it
                    answered = true
                }
                if (ranked().any { it.kind != ReleaseKind.Episode }) break
            }
        }
        if (!background && ranked().none { it.kind == ReleaseKind.Episode }) {
            query("${d.title} ${s}E${episode.toString().padStart(2, '0')}")?.let {
                hits += it
                answered = true
            }
        }
        val all = ranked().filter { !background || it.kind != ReleaseKind.Episode }
        if (!packKnown) saveRanked(seasonKey, all.filter { it.kind != ReleaseKind.Episode })
        val candidates = saveRanked(id, all)
        if (tryCandidates(id, target, candidates)) return
        val failed = !answered || failed(hits, id)
        val at = now()
        if (!packKnown) library.saveFinding(seasonKey, Finding(false, null, at, failed))
        if (!background) library.saveFinding(id, Finding(false, null, at, failed))
    }

    // A failed search, or torrents that never answered, may work soon; no fit won't.
    private fun failed(hits: List<TorrentHit>?, key: MediaId): Boolean {
        val tried = library.candidates(key).filter { it.state != CandidateState.Untried }
        return hits == null || (tried.isNotEmpty() && tried.all { it.state == CandidateState.Unreachable })
    }

    /** Replaces [key]'s candidates with [ranked], keeping the torrent in use listed last. */
    private fun saveRanked(key: MediaId, ranked: List<VideoReleases.Ranked>): List<TorrentCandidate> {
        val list = ranked.take(MAX_CANDIDATES).mapIndexed { i, r ->
            TorrentCandidate(r.hit.link, r.hit.title, r.hit.seeders, r.hit.webSeed, r.hit.sizeBytes, i, CandidateState.Untried, r.hit.infoHash)
        }
        val chosen = library.candidates(key).firstOrNull { it.state == CandidateState.Chosen }
        val kept = chosen?.takeIf { c -> list.none { it.link == c.link } }?.copy(rank = list.size)
        library.saveCandidates(key, list + listOfNotNull(kept))
        return list
    }

    /** Which file plays [target] and, for a season pack, every other episode it holds. */
    private fun filesFor(target: VideoTarget, info: TorrentInfo): Map<MediaId, Int> {
        val show = target.tmdbId ?: return emptyMap()
        val season = target.season
        val episode = target.episode
        if (season == null || episode == null) {
            // Cached by the catalog after the search; without it, an anthology can't be told apart.
            val d = runCatching { catalog()?.movie(show) }.getOrNull()
            return VideoReleases.movieFile(info, d?.title, d?.year, d?.runtimeMin)?.let { mapOf(TmdbIds.movie(show) to it) }.orEmpty()
        }
        val pack = VideoReleases.episodeFiles(info, season)
        if (pack.size > 1) return pack.mapKeys { TmdbIds.episode(show, season, it.key) }
        return VideoReleases.episodeFile(info, season, episode)?.let { mapOf(TmdbIds.episode(show, season, episode) to it) }.orEmpty()
    }

    // From [key]'s own list too, as a movie has no season list.
    private fun stalledFor(key: MediaId, target: VideoTarget): Set<String> = listOfNotNull(key, seasonOf(target)).distinct()
        .flatMap(library::candidates).filter { it.state == CandidateState.Stalled }.mapNotNull { it.infoHash }.toSet()

    private class Fit(val candidate: TorrentCandidate, val info: TorrentInfo, val files: Map<MediaId, Int>)

    /** Uses the first of [candidates] to answer and hold [target], skipping torrents stalled for the season. */
    private suspend fun tryCandidates(key: MediaId, target: VideoTarget, candidates: List<TorrentCandidate>): Boolean {
        val wanted = idOf(target) ?: return false
        val stalled = stalledFor(key, target)
        val tries = candidates.filter { it.infoHash == null || it.infoHash !in stalled }.take(MAX_TRIES)
        val fit = firstFit(tries) { c, info ->
            if (info == null) {
                library.saveCandidate(key, c.copy(state = CandidateState.Unreachable))
                return@firstFit null
            }
            val found = filesFor(target, info)
            if (wanted !in found || info.infoHash in stalled) {
                val state = if (info.infoHash in stalled) CandidateState.Stalled else CandidateState.Unfit
                library.saveCandidate(key, c.copy(state = state, infoHash = info.infoHash, matched = found.size))
                drop(info.infoHash)
                return@firstFit null
            }
            Fit(c, info, found)
        } ?: return false
        save(key, target, fit)
        log("Chose \"${fit.candidate.title}\" for $wanted")
        return true
    }

    // Opens [PARALLEL_OPENS] at a time; each that fails frees its slot for the next at once.
    private suspend fun firstFit(list: List<TorrentCandidate>, judge: suspend (TorrentCandidate, TorrentInfo?) -> Fit?): Fit? {
        // Without a dispatcher, as in tests, torrents open one at a time.
        if (opening[ContinuationInterceptor] == null) {
            for (c in list) judge(c, openNow(c.link, run))?.let { return it }
            return null
        }
        val results = Channel<Pair<TorrentCandidate, TorrentInfo?>>(Channel.UNLIMITED)
        val run = run
        var next = 0
        var running = 0
        fun launchNext() {
            val c = list[next++]
            running++
            detached.launch { results.send(c to runCatching { openNow(c.link, run) }.getOrNull()) }
        }
        repeat(minOf(PARALLEL_OPENS, list.size)) { launchNext() }
        var kept: String? = null
        try {
            while (running > 0) {
                val (c, info) = results.receive()
                running--
                judge(c, info)?.let { fit ->
                    kept = fit.info.infoHash
                    return fit
                }
                if (next < list.size) launchNext()
            }
            return null
        } finally {
            // Opens still running after a fit only waste the engine's time if kept.
            val rest = running
            val keep = kept
            if (rest > 0) {
                detached.launch {
                    repeat(rest) { results.receive().second?.infoHash?.takeIf { it != keep }?.let { drop(it) } }
                }
            }
        }
    }

    private suspend fun openNow(link: String, run: BackgroundRun?): TorrentInfo? {
        val before = if (run == null) emptySet() else runCatching { streaming.torrents().toSet() }.getOrDefault(emptySet())
        val info = try {
            sources.open(link, OPEN_TIMEOUT_SECS)
        } catch (_: StreamException) {
            null
        } ?: return null
        // A torrent already in the engine belongs to whoever added it.
        if (run == null) state.withLock { touched += info.infoHash } else if (info.infoHash !in before) run.opened(info.infoHash)
        return info
    }

    private suspend fun open(link: String): TorrentInfo? {
        val run = run
        return blocking { openNow(link, run) }
    }

    // Without a dispatcher, as in tests, the call runs inline.
    private suspend fun <T> blocking(block: suspend () -> T): T =
        if (opening[ContinuationInterceptor] == null) block() else detached.async { block() }.await()

    /** Removes a torrent nothing streams from: one that doesn't fit, or that lost the race to open. */
    private suspend fun drop(hash: String) {
        if (library.hasTorrentSources(hash) || inUse(hash)) return
        runCatching { streaming.remove(hash) }
        library.forgetTorrent(hash)
    }

    /** Saves [fit] for [target]; [byHand] lets a chosen pack move every episode it holds. */
    private fun save(key: MediaId, target: VideoTarget, fit: Fit, byHand: Boolean = false) {
        val at = now()
        val hash = fit.info.infoHash
        val pack = seasonOf(target)?.takeIf { fit.files.size > 1 }
        val wanted = idOf(target)
        val stalled = stalledFor(key, target)
        library.batch {
            // A pack shows as in use on every episode's list, as the season's list is theirs.
            for (list in listOfNotNull(key, pack).distinct()) {
                val all = library.candidates(list)
                all.filter { it.state == CandidateState.Chosen && it.link != fit.candidate.link }
                    .forEach { library.saveCandidate(list, it.copy(state = CandidateState.Fits)) }
                val mine = all.firstOrNull { it.link == fit.candidate.link } ?: if (list == key) fit.candidate else continue
                library.saveCandidate(list, mine.copy(state = CandidateState.Chosen, infoHash = hash, matched = fit.files.size))
            }
            for ((item, file) in fit.files) {
                val old = library.sources(item).map { it.source }.filterIsInstance<MediaSource.TorrentFile>()
                // A pack leaves other episodes on another torrent, as one picked by hand, unless it stalled.
                if (!byHand && item != wanted && old.any { it.infoHash != hash && it.infoHash !in stalled }) continue
                old.forEach { library.removeSource(item, it) }
                // A cached copy of another torrent's file would keep winning over the new choice.
                if (old.none { it.infoHash == hash }) evict(item)
                val size = fit.info.files.firstOrNull { it.index == file }?.sizeBytes
                library.addSource(item, StoredSource(MediaSource.TorrentFile(hash, file), size, false, at))
                library.saveFinding(item, Finding(true, hash, at))
            }
            pack?.let { library.saveFinding(it, Finding(true, hash, at)) }
        }
    }

    private suspend fun chooseLocked(target: VideoTarget, link: String): String? {
        val id = idOf(target) ?: return "That version is gone."
        val key = listOfNotNull(id, seasonOf(target)).firstOrNull { k -> library.candidates(k).any { it.link == link } }
            ?: return "That version is gone."
        val candidate = library.candidates(key).first { it.link == link }
        val info = open(link)
        if (info == null) {
            library.saveCandidate(key, candidate.copy(state = CandidateState.Unreachable))
            return "No peer sent that torrent's details in time."
        }
        val found = filesFor(target, info)
        if (id !in found) {
            library.saveCandidate(key, candidate.copy(state = CandidateState.Unfit, infoHash = info.infoHash, matched = found.size))
            drop(info.infoHash)
            return "That torrent doesn't hold this video."
        }
        save(key, target, Fit(candidate, info, found), byHand = true)
        return null
    }

    private companion object {
        const val MAX_TRIES = 6
        const val PARALLEL_OPENS = 3
        const val MAX_CANDIDATES = 16

        /** A torrent with peers sends its details in seconds; waiting longer rarely helps. */
        const val OPEN_TIMEOUT_SECS = 20
        const val RETRY_MISSING_MS = 24L * 60 * 60 * 1000
        const val RETRY_FAILED_MS = 10L * 60 * 1000
    }
}
