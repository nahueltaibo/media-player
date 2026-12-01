package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.SuggestedAlbum
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where discovery stands, for the diagnostics page. */
data class DiscoveryStats(
    val counts: Map<SuggestionState, Long>,
    val searchesToday: Int,
    val resolvesToday: Int,
    val totals: Map<DiscoveryTotal, Long>,
)

/**
 * Resolves suggested albums ahead of time, within daily budgets, so the For you row shows only
 * albums that play. It runs while Settings has it on and [allowed] holds, and stops when either ends.
 */
class PreResolver(
    private val library: MediaLibrary,
    private val catalog: MusicCatalog,
    private val streaming: Streaming,
    private val resolver: AlbumResolver,
    private val discovery: Discovery,
    private val log: DiscoveryLog,
    /** An unmetered network, nothing streaming and privacy letting traffic through. */
    private val allowed: StateFlow<Boolean>,
    /** Torrents the player still needs, which a clean-up must not remove. */
    private val busyHashes: suspend () -> Set<String>,
    private val now: () -> Long,
) {
    private val _enabled = MutableStateFlow(library.setting(ENABLED) == "true")
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val running = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var resolvesThisRun = 0

    fun setEnabled(on: Boolean) {
        library.saveSetting(ENABLED, on.toString())
        _enabled.value = on
        if (on) wake.trySend(Unit)
    }

    private fun canRun() = _enabled.value && allowed.value

    /** One pass: discovery, re-checks, then resolves. Returns at once when it may not run. */
    suspend fun run() {
        if (!canRun() || !running.tryLock()) return
        try {
            coroutineScope {
                val work = launch {
                    discovery.refresh(stop = { !canRun() })
                    resolvesThisRun = 0
                    recheckVerified()
                    resolveSearched()
                }
                val stop = launch {
                    combine(_enabled, allowed) { on, ok -> on && ok }.first { !it }
                    work.cancel()
                }
                work.join()
                stop.cancel()
            }
        } finally {
            running.unlock()
        }
    }

    private suspend fun recheckVerified() {
        val due = library.suggestions(SuggestionState.Verified).filter { now() - it.checkedAtMs >= RECHECK_AFTER_MS }
        for (s in due.take(RECHECKS_PER_RUN)) {
            val (album, tracks) = saved(s) ?: continue
            val ok = background { run -> resolver.recheck(album, tracks, run, fallback = budgetLeft()) } ?: continue
            library.setSuggestionState(s.albumId, if (ok) SuggestionState.Verified else SuggestionState.Stale, now())
        }
    }

    private suspend fun resolveSearched() {
        for (s in queue(now())) {
            if (rowCount() >= ROW_TARGET || !budgetLeft()) return
            // A first resolve searches for the album and for its artist.
            if (log.searchesToday() + 2 > Discovery.MAX_SEARCHES_PER_DAY && s.state != SuggestionState.Stale) return
            val (album, tracks) = saved(s) ?: continue
            log.count(DiscoveryTotal.Attempted)
            val ok = background { run ->
                if (s.state == SuggestionState.Stale) {
                    resolver.recheck(album, tracks, run, fallback = true)
                } else {
                    resolver.preResolve(album, tracks, run)
                }
            } ?: continue
            val state = when {
                ok -> SuggestionState.Verified
                s.state == SuggestionState.Stale -> SuggestionState.Stale
                else -> SuggestionState.Missing
            }
            library.setSuggestionState(s.albumId, state, now())
            if (ok) log.count(DiscoveryTotal.Verified)
        }
    }

    private fun budgetLeft() = resolvesThisRun < RESOLVES_PER_RUN && log.resolvesToday() < RESOLVES_PER_DAY

    /**
     * Runs one background resolve, then charges what it spent and removes the torrents it added.
     * Null when it failed; a cancel, by a user call or a lost condition, ends the whole run.
     */
    private suspend fun background(block: suspend (BackgroundRun) -> Boolean): Boolean? {
        val run = BackgroundRun(::discard)
        try {
            return block(run)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        } finally {
            withContext(NonCancellable) {
                repeat(run.searches) { log.countSearch() }
                if (run.probed) {
                    resolvesThisRun++
                    log.countResolve()
                }
                run.close().forEach { discard(it) }
            }
        }
    }

    // Its link stays while a source streams from it, so a play can add it back.
    private suspend fun discard(hash: String) {
        if (!resolver.mayDiscard(hash) || hash in busyHashes()) return
        runCatching { streaming.remove(hash) }
        if (!library.hasTorrentSources(hash)) library.forgetTorrent(hash)
    }

    /** Searched albums best first, then Stale ones due another try, artists short of two Verified first. */
    private fun queue(t: Long): List<SuggestedAlbum> {
        val verified = library.suggestions(SuggestionState.Verified).groupingBy { Discovery.normalized(it.artistName) }.eachCount()
        val searched = library.suggestions(SuggestionState.Searched).filter { t - it.checkedAtMs < Discovery.SEARCHED_TTL_MS }
        val stale = library.suggestions(SuggestionState.Stale).filter { t - it.checkedAtMs >= STALE_RETRY_MS }
        return (searched + stale).sortedWith(
            compareBy<SuggestedAlbum> { (verified[Discovery.normalized(it.artistName)] ?: 0) >= PER_ARTIST }
                .thenByDescending { it.score },
        )
    }

    /** How many albums the row could show from fresh Verified ones. */
    private fun rowCount() = capped(
        library.suggestions(SuggestionState.Verified).filter { now() - it.checkedAtMs < VERIFIED_TTL_MS },
    ).size

    /**
     * The album and its tracks as library items, saved from the catalog if needed. The
     * suggestion row is already there, so saving them never adds them to browsing.
     */
    private fun saved(s: SuggestedAlbum): Pair<Album, List<Track>>? {
        val album = library.item(s.albumId) as? Album
        val tracks = library.children(s.albumId).filterIsInstance<Track>()
        if (album != null && tracks.isNotEmpty()) return album to tracks
        val detail = try {
            catalog.album(s.catalogId)
        } catch (_: CatalogException) {
            return null
        }
        // Another id would save an album no suggestion row hides.
        if (CatalogIds.album(detail.id) != s.albumId || library.suggestion(s.albumId) == null) return null
        return library.saveCatalogAlbum(detail, now())
    }

    /** Up to [ROW_SIZE] albums to show, best first; only ones on the device while switched off. */
    fun row(): List<SuggestedAlbum> =
        capped(library.shownSuggestions(now() - VERIFIED_TTL_MS, streams = _enabled.value)).take(ROW_SIZE)

    private fun capped(suggestions: List<SuggestedAlbum>): List<SuggestedAlbum> {
        val perArtist = HashMap<String, Int>()
        return suggestions.filter {
            val key = Discovery.normalized(it.artistName)
            val n = perArtist[key] ?: 0
            perArtist[key] = n + 1
            n < PER_ARTIST
        }
    }

    fun stats() = DiscoveryStats(
        library.suggestionCounts(),
        log.searchesToday(),
        log.resolvesToday(),
        DiscoveryTotal.entries.associateWith(log::total),
    )

    /** Runs now and every [EVERY_MS], and as soon as running is allowed again. */
    fun follow(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { run() }
                withTimeoutOrNull(EVERY_MS) { wake.receive() }
            }
        }
        scope.launch(Dispatchers.Default) {
            combine(_enabled, allowed) { on, ok -> on && ok }.filter { it }.collect { wake.trySend(Unit) }
        }
    }

    companion object {
        private const val ENABLED = "discovery.enabled"
        const val ROW_SIZE = 10
        const val ROW_TARGET = 10
        const val PER_ARTIST = 2
        const val RESOLVES_PER_RUN = 5
        const val RESOLVES_PER_DAY = 10
        const val RECHECKS_PER_RUN = 5
        const val VERIFIED_TTL_MS = 14 * DiscoveryLog.DAY_MS
        const val RECHECK_AFTER_MS = 10 * DiscoveryLog.DAY_MS
        const val STALE_RETRY_MS = 3 * DiscoveryLog.DAY_MS
        private const val EVERY_MS = 15 * 60_000L
    }
}
