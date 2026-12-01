package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.SuggestedAlbum
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Where discovery stands, for the diagnostics page. */
data class DiscoveryStats(
    val counts: Map<SuggestionState, Long>,
    val searchesToday: Int,
    val resolvesToday: Int,
    val totals: Map<DiscoveryTotal, Long>,
)

/**
 * Resolves suggested albums ahead of time, so the Music home row shows only albums that play.
 * It runs while the app is open, on an unmetered network, while nothing streams and privacy
 * lets traffic through ([allowed]), and only when Settings has it on.
 *
 * Each run re-checks Verified albums older than [RECHECK_AFTER_MS], then, while fewer than
 * [ROW_TARGET] are Verified, resolves up to [RESOLVES_PER_RUN] of the best Searched ones,
 * [RESOLVES_PER_DAY] a day. A resolved torrent leaves the engine at once; its sources and
 * link stay, so a play adds it back.
 */
class PreResolver(
    private val library: MediaLibrary,
    private val catalog: MusicCatalog,
    private val streaming: Streaming,
    private val resolver: AlbumResolver,
    private val discovery: Discovery,
    private val log: DiscoveryLog,
    private val allowed: StateFlow<Boolean>,
    /** Torrents the player still needs, which a clean-up must not remove. */
    private val busyHashes: suspend () -> Set<String>,
    private val now: () -> Long,
) {
    private val _enabled = MutableStateFlow(library.setting(ENABLED) != "false")
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val running = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)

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
            discovery.refresh(stop = { !canRun() })
            recheckVerified()
            resolveSearched()
        } finally {
            running.unlock()
        }
    }

    private suspend fun recheckVerified() {
        val due = library.suggestions(SuggestionState.Verified).filter { now() - it.checkedAtMs >= RECHECK_AFTER_MS }
        for (s in due.take(RECHECKS_PER_RUN)) {
            if (!canRun()) return
            val (album, tracks) = saved(s) ?: continue
            val ok = cleaningUp { runCatching { resolver.recheck(album, tracks) }.getOrDefault(false) }
            library.setSuggestionState(s.albumId, if (ok) SuggestionState.Verified else SuggestionState.Stale, now())
        }
    }

    private suspend fun resolveSearched() {
        val t = now()
        if (verifiedCount(t) >= ROW_TARGET) return
        val budget = minOf(RESOLVES_PER_RUN, RESOLVES_PER_DAY - log.resolvesToday())
        if (budget <= 0) return
        for (s in queue(t).take(budget)) {
            if (!canRun() || log.resolvesToday() >= RESOLVES_PER_DAY) return
            val (album, tracks) = saved(s) ?: continue
            log.countResolve()
            log.count(DiscoveryTotal.Attempted)
            val ok = cleaningUp {
                runCatching {
                    if (s.state == SuggestionState.Stale) resolver.recheck(album, tracks) else resolver.preResolve(album, tracks)
                }.getOrDefault(false)
            }
            val state = when {
                ok -> SuggestionState.Verified
                s.state == SuggestionState.Stale -> SuggestionState.Stale
                else -> SuggestionState.Missing
            }
            library.setSuggestionState(s.albumId, state, now())
            if (ok) log.count(DiscoveryTotal.Verified)
            if (verifiedCount(now()) >= ROW_TARGET) return
        }
    }

    /**
     * Searched albums best first, then Stale ones due another try, favouring artists with fewer
     * than [PER_ARTIST] Verified so the row isn't one artist's.
     */
    private fun queue(t: Long): List<SuggestedAlbum> {
        val verified = library.suggestions(SuggestionState.Verified).groupingBy { Discovery.normalized(it.artistName) }.eachCount()
        val searched = library.suggestions(SuggestionState.Searched).filter { t - it.checkedAtMs < Discovery.SEARCHED_TTL_MS }
        val stale = library.suggestions(SuggestionState.Stale).filter { t - it.checkedAtMs >= STALE_RETRY_MS }
        return (searched + stale).sortedWith(
            compareBy<SuggestedAlbum> { (verified[Discovery.normalized(it.artistName)] ?: 0) >= PER_ARTIST }
                .thenByDescending { it.score },
        )
    }

    private fun verifiedCount(t: Long) =
        library.suggestions(SuggestionState.Verified).count { t - it.checkedAtMs < VERIFIED_TTL_MS }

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

    /** Runs [block], then removes the torrents it added to the engine, unless the player took them up. */
    private suspend fun <T> cleaningUp(block: suspend () -> T): T {
        val before = runCatching { streaming.torrents().toSet() }.getOrDefault(emptySet())
        try {
            return block()
        } finally {
            val busy = busyHashes()
            runCatching { streaming.torrents() }.getOrDefault(emptyList())
                .filter { it !in before && it !in busy }
                .forEach { runCatching { streaming.remove(it) } }
        }
    }

    /** Up to [ROW_SIZE] albums to show, best first and at most [PER_ARTIST] per artist. */
    fun row(): List<SuggestedAlbum> {
        val perArtist = HashMap<String, Int>()
        return library.shownSuggestions(now() - VERIFIED_TTL_MS).filter {
            val key = Discovery.normalized(it.artistName)
            val n = perArtist[key] ?: 0
            perArtist[key] = n + 1
            n < PER_ARTIST
        }.take(ROW_SIZE)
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
