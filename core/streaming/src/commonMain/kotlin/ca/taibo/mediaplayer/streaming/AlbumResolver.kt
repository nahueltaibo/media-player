package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.Finding
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.db.TorrentCandidate
import ca.taibo.mediaplayer.engine.CatalogAlbumDetail
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/**
 * Catalog ids in the library, namespaced by source so they never meet local ones: a catalog
 * id "dz:4938" becomes "dz:artist:4938". A bare id is a MusicBrainz one, as saved albums have.
 */
object CatalogIds {
    private val sources = setOf("mb", "dz", "it")

    fun artist(id: String) = media("artist", id)

    fun album(id: String) = media("album", id)

    fun track(albumId: String, trackId: String): MediaId {
        val (source, album) = split(albumId)
        return MediaId("$source:track:$album:${split(trackId).second}")
    }

    fun isCatalog(id: MediaId) = id.value.substringBefore(':') in sources

    /** The catalog id an artist or album came from: the reverse of [artist] and [album]. */
    fun catalogId(id: MediaId): String? {
        val parts = id.value.split(':', limit = 3)
        if (parts.size < 3 || parts[0] !in sources) return null
        return if (parts[0] == "mb") parts[2] else "${parts[0]}:${parts[2]}"
    }

    private fun split(id: String) = if (':' in id) id.substringBefore(':') to id.substringAfter(':') else "mb" to id

    private fun media(kind: String, id: String) = split(id).let { (source, raw) -> MediaId("$source:$kind:$raw") }
}

/** Saves a catalog album and its tracks to the library, so they queue, like and log as local ones do. */
fun MediaLibrary.saveCatalogAlbum(detail: CatalogAlbumDetail, nowMs: Long): Pair<Album, List<Track>> {
    val artistId = detail.artistId?.let(CatalogIds::artist)
    val album = Album(CatalogIds.album(detail.id), detail.title, artistId, detail.artistName, detail.year, detail.coverUrl)
    val tracks = detail.tracks.map {
        Track(
            id = CatalogIds.track(detail.id, it.id),
            title = it.title,
            artistId = artistId,
            artistName = it.artist,
            albumId = album.id,
            albumTitle = detail.title,
            trackNumber = it.number,
            discNumber = it.disc,
            durationMs = it.durationMs,
            artworkUrl = detail.coverUrl,
        )
    }
    batch {
        if (artistId != null) {
            val photo = (item(artistId) as? Artist)?.artworkUrl
            upsert(Artist(artistId, detail.artistName, photo), nowMs)
        }
        upsert(album, nowMs)
        tracks.forEach { upsert(it, nowMs) }
    }
    return album to tracks
}

/** Where an album's tracks stand. */
sealed interface AlbumAvailability {
    data object Unknown : AlbumAvailability

    data object Checking : AlbumAvailability

    /** [tracks] maps each track to whether it plays from the device, streams, or wasn't found. */
    data class Known(val tracks: Map<MediaId, TrackAvailability>) : AlbumAvailability
}

enum class TrackAvailability { Downloaded, ReadyToStream, NotFound }

/** Replaces a stalled stream's torrent. True when [track] now streams from another one. */
fun interface StreamFallback {
    suspend fun replace(track: MediaId, stalledHash: String): Boolean
}

/**
 * One background resolve: the torrents it newly added, for its caller to remove, and the work it
 * spent. A torrent whose open finishes after [close] goes to [discard] instead.
 */
class BackgroundRun(private val discard: suspend (String) -> Unit) {
    private val mutex = Mutex()
    private val hashes = mutableSetOf<String>()
    private var closed = false

    @Volatile
    var searches = 0
        internal set

    /** True once a torrent was probed: the run then counts as a full resolve. */
    @Volatile
    var probed = false
        internal set

    internal suspend fun opened(hash: String) {
        if (mutex.withLock { if (!closed) hashes += hash; closed }) discard(hash)
    }

    /** The torrents added so far; later ones are discarded as they come. */
    suspend fun close(): Set<String> = mutex.withLock {
        closed = true
        hashes.toSet()
    }
}

/**
 * Finds a torrent for a catalog album and the file of each track in it. Searches for the album
 * and for the artist, whose discographies often hold albums no torrent of their own does. Adds
 * the best results a few at a time and keeps the first in which most tracks are found and data
 * arrives fast, else the fastest of those that fit. Every result considered is remembered, so
 * a stalled stream can move to the next one, and later plays use the choice without searching.
 * A discography that fits is remembered for the artist's other albums.
 */
class AlbumResolver(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val now: () -> Long,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val opening: CoroutineContext = Dispatchers.IO,
) : StreamFallback {
    private val lock = Mutex()

    @Volatile
    private var background: Job? = null

    @Volatile
    private var run: BackgroundRun? = null

    // User calls in progress and the torrents they opened, which background clean-up leaves,
    // and background torrents waiting for the user calls to end before they are removed.
    private val state = Mutex()
    private var foregroundCalls = 0
    private val touched = mutableSetOf<String>()
    private val pendingDiscard = mutableSetOf<String>()
    private var busy: suspend () -> Set<String> = { emptySet() }

    // Blocking engine calls run apart, so cancelling a background resolve frees the lock at once.
    private val detached = CoroutineScope(SupervisorJob() + opening)

    /** Each track's availability from what is already known, without searching. */
    fun availability(album: Album, tracks: List<Track>): AlbumAvailability =
        if (library.finding(album.id) == null && tracks.none { local(it.id) }) AlbumAvailability.Unknown else known(tracks)

    /** Resolves the album unless it already was; returns each track's availability. Blocks. */
    suspend fun resolve(album: Album, tracks: List<Track>): AlbumAvailability {
        // Nothing to search, as for the offline keeper's periodic checks: leave background work be.
        if (!due(album)) return known(tracks)
        return foreground {
            if (due(album)) search(album, tracks)
            known(tracks)
        }
    }

    private fun due(album: Album): Boolean {
        val finding = library.finding(album.id) ?: return true
        val retryAfter = if (finding.searchFailed) RETRY_FAILED_MS else RETRY_MISSING_MS
        return !finding.found && now() - finding.checkedAtMs > retryAfter
    }

    /** The torrents considered for [album], in the order they are tried. */
    fun versions(album: Album): List<TorrentCandidate> = library.candidates(album.id)

    /**
     * Uses the torrent at [link] for [album], as the user picked it: any number of matched
     * tracks will do. Returns null on success, else a sentence to show.
     */
    suspend fun choose(album: Album, tracks: List<Track>, link: String): String? = foreground {
        val candidate = library.candidates(album.id).firstOrNull { it.link == link } ?: return@foreground "That version is gone."
        val info = open(link)
        if (info == null) {
            library.saveCandidate(album.id, candidate.copy(state = CandidateState.Unreachable))
            return@foreground "No peer sent that torrent's details in time."
        }
        val wanted = tracks.filterNot { local(it.id) }
        val matched = match(info, wanted)
        if (matched.isEmpty()) {
            library.saveCandidate(album.id, candidate.copy(state = CandidateState.Unfit, infoHash = info.infoHash, matched = 0))
            drop(info.infoHash)
            return@foreground "None of the album's tracks are in that torrent."
        }
        save(album, wanted, info, matched, candidate.copy(infoHash = info.infoHash, matched = matched.size))
        null
    }

    /** Searches again now, whatever was found before. Keeps the current torrent if nothing better fits. */
    suspend fun retry(album: Album, tracks: List<Track>): AlbumAvailability = foreground {
        search(album, tracks)
        known(tracks)
    }

    override suspend fun replace(track: MediaId, stalledHash: String): Boolean = foreground {
        val albumId = (library.item(track) as? Track)?.albumId ?: return@foreground false
        val album = library.item(albumId) as? Album ?: return@foreground false
        val tracks = library.children(albumId).filterIsInstance<Track>()
        val picked = tryCandidates(album, tracks, others(albumId, stalledHash), Bar.Play)
        // A stall takes a suggestion off the row unless its new torrent has a suggestion's peers.
        if (library.suggestion(albumId) != null && (picked?.peers ?: 0) < MIN_PEERS) {
            library.setSuggestionState(albumId, SuggestionState.Stale, now())
            DiscoveryLog.count(library, DiscoveryTotal.Stalled)
        }
        picked != null
    }

    /**
     * Resolves a suggested album in the background: true only for a fast torrent with most tracks
     * and [MIN_PEERS] live peers. Any user call cancels it. An album found before is re-checked.
     */
    suspend fun preResolve(album: Album, tracks: List<Track>, run: BackgroundRun): Boolean = inBackground(run) {
        if (library.finding(album.id)?.found == true) {
            recheckLocked(album, tracks, fallback = true)
        } else {
            search(album, tracks, Bar.Suggest) != null
        }
    }

    /**
     * Checks from its details alone that the album's torrent still has [MIN_PEERS] live peers.
     * Failing that, and with [fallback], tries the album's other torrents as [preResolve] would.
     */
    suspend fun recheck(album: Album, tracks: List<Track>, run: BackgroundRun, fallback: Boolean): Boolean =
        inBackground(run) { recheckLocked(album, tracks, fallback) }

    /** The discography that last fit one of [artist]'s albums, if any. */
    fun rememberedCollection(artist: MediaId): TorrentHit? {
        val saved = library.setting(collectionKey(artist)) ?: return null
        val link = saved.substringBefore('\n')
        return TorrentHit(saved.substringAfter('\n', link), link, null, null, null, false, 0)
    }

    /** True when a remembered discography's years span [album]'s. */
    fun spansAlbum(hit: TorrentHit, album: Album) = isCollection(hit.title, album) && spans(hit.title, album.year)

    /** User calls first stop any background resolve, so they never wait minutes for the lock. */
    private suspend fun <T> foreground(block: suspend () -> T): T {
        state.withLock { foregroundCalls++ }
        try {
            background?.cancel()
            return lock.withLock { block() }
        } finally {
            withContext(NonCancellable) {
                state.withLock {
                    foregroundCalls--
                    drainLocked()
                }
            }
        }
    }

    /**
     * Removes torrents a background run added, with their links unless a source uses them. While
     * a user call runs they wait; one it opened, or one in [busy], stays.
     */
    suspend fun discardBackground(hashes: Collection<String>, busy: suspend () -> Set<String>) = state.withLock {
        this.busy = busy
        pendingDiscard += hashes
        drainLocked()
    }

    // Holds the state lock throughout, so no user call can start using a torrent mid-removal.
    // The follower's lock is only ever taken inside this one, never the other way round.
    private suspend fun drainLocked() {
        if (foregroundCalls > 0 || pendingDiscard.isEmpty()) return
        val inUse = runCatching { busy() }.getOrElse { return }
        for (hash in pendingDiscard.toList()) {
            pendingDiscard -= hash
            if (hash in touched || hash in inUse) continue
            runCatching { streaming.remove(hash) }
            if (!library.hasTorrentSources(hash)) library.forgetTorrent(hash)
        }
    }

    private suspend fun <T> inBackground(run: BackgroundRun, block: suspend () -> T): T = coroutineScope {
        state.withLock { drainLocked() }
        val job = async {
            lock.withLock {
                this@AlbumResolver.run = run
                try {
                    block()
                } finally {
                    this@AlbumResolver.run = null
                }
            }
        }
        background = job
        try {
            job.await()
        } finally {
            if (background === job) background = null
        }
    }

    private suspend fun recheckLocked(album: Album, tracks: List<Track>, fallback: Boolean): Boolean {
        val hash = library.finding(album.id)?.takeIf { it.found }?.infoHash
        if (hash != null) {
            val link = library.candidates(album.id).firstOrNull { it.infoHash == hash }?.link
                ?: library.torrent(hash)?.link ?: "magnet:?xt=urn:btih:$hash"
            val info = open(link)
            if (info != null && livePeers(info.infoHash) >= MIN_PEERS) return true
        }
        if (!fallback) return false
        return tryCandidates(album, tracks, others(album.id, hash), Bar.Suggest) != null
    }

    /** Marks the torrent [hash] stalled and returns the album's other torrents worth trying. */
    private fun others(albumId: MediaId, hash: String?): List<TorrentCandidate> {
        val all = library.candidates(albumId)
        all.filter { hash != null && it.infoHash == hash }.forEach { library.saveCandidate(albumId, it.copy(state = CandidateState.Stalled)) }
        return all.filter { it.infoHash != hash && (it.state == CandidateState.Untried || it.state == CandidateState.Fits) }
    }

    /** The most live peers seen within [RECHECK_SECS] of watching an open torrent. */
    private suspend fun livePeers(infoHash: String): Int {
        var peers = 0
        repeat(RECHECK_SECS) {
            peers = maxOf(peers, runCatching { streaming.stats(infoHash).peersLive }.getOrDefault(0))
            if (peers >= MIN_PEERS) return peers
            wait(1_000)
        }
        return peers
    }

    private fun known(tracks: List<Track>) = AlbumAvailability.Known(
        tracks.associate { track ->
            track.id to when (sources.playable(track.id)) {
                is PlaySource.Local -> TrackAvailability.Downloaded
                is PlaySource.Stream, is PlaySource.Remote -> TrackAvailability.ReadyToStream
                null -> TrackAvailability.NotFound
            }
        },
    )

    private fun local(id: MediaId) = sources.playable(id) is PlaySource.Local

    /** Returns the torrent chosen in this search, if one cleared [bar]. */
    private suspend fun search(album: Album, tracks: List<Track>, bar: Bar = Bar.Play): TorrentCandidate? {
        // An album query alone misses albums that only come inside a discography.
        val queries = listOfNotNull(listOfNotNull(album.artistName, album.title).joinToString(" "), album.artistName).distinct()
        val answers = queries.map { q ->
            run?.let { it.searches++ }
            blocking { runCatching { streaming.search(q, music = true) }.getOrNull() }
        }
        val hits = answers.filterNotNull().takeIf { it.isNotEmpty() }?.flatten()?.distinctBy { it.link }
        val chosen = library.candidates(album.id).firstOrNull { it.state == CandidateState.Chosen }
        val remembered = album.artistId?.let(::rememberedCollection)
        val found = listOfNotNull(remembered) + candidates(hits.orEmpty(), album).filter { it.link != remembered?.link }
        val ranked = found.mapIndexed { i, hit ->
            TorrentCandidate(hit.link, hit.title, hit.seeders, hit.webSeed, hit.sizeBytes, i, CandidateState.Untried, hit.infoHash)
        }
        // The torrent in use stays listed, last, even when this search no longer returns it.
        val kept = chosen?.takeIf { c -> found.none { it.link == c.link } }?.copy(rank = ranked.size)
        library.saveCandidates(album.id, ranked + listOfNotNull(kept))
        val picked = tryCandidates(album, tracks, ranked, bar)
        if (picked != null || kept != null) return picked
        // A failed search, or torrents that never answered, may work soon; no fit won't.
        val failed = hits == null || (ranked.isNotEmpty() && library.candidates(album.id).take(MAX_TRIES).all { it.state == CandidateState.Unreachable })
        library.saveFinding(album.id, Finding(found = false, infoHash = null, checkedAtMs = now(), searchFailed = failed))
        return null
    }

    private class Fit(val candidate: TorrentCandidate, val info: TorrentInfo, val matched: Map<MediaId, Int>, val bps: Long)

    /**
     * What a torrent must do to be chosen. [Play] takes the fastest fit when none is fast;
     * [Suggest], for albums shown unasked, wants nearly every track, speed and [MIN_PEERS] peers.
     */
    private enum class Bar(val share: Int, val minPeers: Int, val slowFits: Boolean) {
        Play(6, 0, true),
        Suggest(8, MIN_PEERS, false),
        ;

        fun needed(tracks: Int) = maxOf(1, (tracks * share + 9) / 10)
    }

    /**
     * Tries up to [MAX_TRIES] of [candidates], opening [PARALLEL_OPENS] at a time since most
     * never answer, and uses the first fast fit in order, else the fastest fit if [bar] allows.
     */
    private suspend fun tryCandidates(
        album: Album,
        tracks: List<Track>,
        candidates: List<TorrentCandidate>,
        bar: Bar = Bar.Play,
    ): TorrentCandidate? {
        val wanted = tracks.filterNot { local(it.id) }
        var slowest: Fit? = null
        for (batch in candidates.take(MAX_TRIES).chunked(PARALLEL_OPENS)) {
            val opened = coroutineScope { batch.map { c -> async { open(c.link) } }.awaitAll() }
            for ((i, c) in batch.withIndex()) {
                val info = opened[i]
                if (info == null) {
                    library.saveCandidate(album.id, c.copy(state = CandidateState.Unreachable))
                    continue
                }
                val matched = match(info, wanted)
                if (matched.size < needed(wanted.size)) {
                    library.saveCandidate(album.id, c.copy(state = CandidateState.Unfit, infoHash = info.infoHash, matched = matched.size))
                    drop(info.infoHash)
                    continue
                }
                if (matched.size < bar.needed(wanted.size)) {
                    library.saveCandidate(album.id, c.copy(state = CandidateState.Fits, infoHash = info.infoHash, matched = matched.size))
                    drop(info.infoHash)
                    continue
                }
                val health = probe(info.infoHash, matched.values.first(), c.webSeed, bar.minPeers)
                val tried = c.copy(infoHash = info.infoHash, matched = matched.size, peers = health.peers)
                if (health.fast && health.peers >= bar.minPeers) {
                    val keep = info.infoHash
                    (listOfNotNull(slowest?.info) + opened.drop(i + 1).filterNotNull())
                        .map { it.infoHash }.filter { it != keep }.forEach(::drop)
                    save(album, wanted, info, matched, tried)
                    return tried
                }
                library.saveCandidate(album.id, tried.copy(state = CandidateState.Fits))
                if (!bar.slowFits) {
                    drop(info.infoHash)
                    continue
                }
                val best = slowest
                if (best == null || health.bps > best.bps) {
                    best?.let { if (it.info.infoHash != info.infoHash) drop(it.info.infoHash) }
                    slowest = Fit(tried, info, matched, health.bps)
                } else if (info.infoHash != best.info.infoHash) {
                    drop(info.infoHash)
                }
            }
        }
        val fit = slowest ?: return null
        save(album, wanted, fit.info, fit.matched, fit.candidate)
        return fit.candidate
    }

    private suspend fun open(link: String): TorrentInfo? {
        val run = run
        return blocking {
            val before = if (run == null) emptySet() else runCatching { streaming.torrents().toSet() }.getOrDefault(emptySet())
            val info = runCatching { sources.open(link, OPEN_TIMEOUT_SECS) }.getOrElse { e ->
                if (e !is StreamException) throw e
                null
            }
            if (info != null) {
                // A torrent already in the engine belongs to whoever added it.
                if (run == null) state.withLock { touched += info.infoHash } else if (info.infoHash !in before) run.opened(info.infoHash)
            }
            info
        }
    }

    // Without a dispatcher, as in tests, the call runs inline.
    private suspend fun <T> blocking(block: suspend () -> T): T =
        if (opening[ContinuationInterceptor] == null) block() else detached.async { block() }.await()

    private fun drop(infoHash: String) {
        runCatching { streaming.remove(infoHash) }
        library.forgetTorrent(infoHash)
    }

    private data class Health(val fast: Boolean, val peers: Int, val bps: Long)

    /**
     * Downloads [file] for a few seconds and measures it: the search's seeder count is often
     * stale. A web seed counts as fast once any data comes, since its server sets the pace.
     * Ends early once fast with [minPeers] live peers.
     */
    private suspend fun probe(infoHash: String, file: Int, webSeed: Boolean, minPeers: Int): Health {
        run?.probed = true
        runCatching { streaming.download(infoHash, file) }
        var peers = 0
        var bps = 0L
        var fast = false
        repeat(PROBE_SECS) {
            wait(1_000)
            val stats = runCatching { streaming.stats(infoHash) }.getOrNull() ?: return@repeat
            peers = maxOf(peers, stats.peersLive)
            bps = maxOf(bps, stats.downloadBps)
            fast = fast || bps >= FAST_BPS || (webSeed && bps > 0)
            if (fast && peers >= minPeers) return Health(true, peers, bps)
        }
        return Health(fast, peers, bps)
    }

    private fun save(album: Album, tracks: List<Track>, info: TorrentInfo, matched: Map<MediaId, Int>, chosen: TorrentCandidate) {
        val at = now()
        library.batch {
            library.saveFinding(album.id, Finding(true, info.infoHash, at))
            library.candidates(album.id).filter { it.state == CandidateState.Chosen && it.link != chosen.link }
                .forEach { library.saveCandidate(album.id, it.copy(state = CandidateState.Fits)) }
            library.saveCandidate(album.id, chosen.copy(state = CandidateState.Chosen))
            val artist = album.artistId
            if (artist != null && isCollection(chosen.title, album)) {
                library.saveSetting(collectionKey(artist), "${chosen.link}\n${chosen.title}")
            }
            for (track in tracks) {
                library.sources(track.id).map { it.source }.filterIsInstance<MediaSource.TorrentFile>()
                    .forEach { library.removeSource(track.id, it) }
                val file = matched[track.id]
                if (file != null) {
                    val size = info.files.firstOrNull { it.index == file }?.sizeBytes
                    library.addSource(track.id, StoredSource(MediaSource.TorrentFile(info.infoHash, file), size, false, at))
                }
                library.saveFinding(track.id, Finding(file != null, info.infoHash.takeIf { file != null }, at))
            }
        }
    }

    /**
     * Each track's file: by title first, then by the track number at the start of a file name.
     * In a torrent of many albums, only the album's own folder counts.
     */
    fun match(info: TorrentInfo, tracks: List<Track>): Map<MediaId, Int> {
        val audio = albumFiles(info.files.filter { it.audio }, tracks.firstOrNull()?.albumTitle)
        val taken = mutableSetOf<Int>()
        val matched = mutableMapOf<MediaId, Int>()
        val multiDisc = tracks.mapNotNull { it.discNumber }.toSet().size > 1
        // Numbers only mean the same track when the torrent holds about this album and no more.
        val byNumber = abs(audio.size - tracks.size) <= 2
        for (track in tracks) {
            val byTitle = streaming.matchTrackFiles(track.title, info.name, audio).firstOrNull { it !in taken }
            val file = byTitle ?: audio.takeIf { byNumber }?.firstOrNull { it.index !in taken && numbered(it, track, multiDisc) }?.index
            if (file != null) {
                taken += file
                matched[track.id] = file
            }
        }
        return matched
    }

    private fun numbered(file: TorrentFileInfo, track: Track, multiDisc: Boolean): Boolean {
        val number = track.trackNumber ?: return false
        val name = file.path.substringAfterLast('/')
        val match = NUMBER.find(name) ?: return false
        val disc = match.groupValues[1].toIntOrNull()
        if (match.groupValues[2].toIntOrNull() != number) return false
        if (!multiDisc) return true
        val folderDisc = DISC.find(file.path)?.groupValues?.get(1)?.toIntOrNull()
        return (disc ?: folderDisc) == (track.discNumber ?: 1)
    }

    /**
     * The results worth adding, in the order to try them:
     * - Titled like the album, with peers or a web seed. Web seeds (server speed whatever the
     *   swarm) alternate with the most seeded, since an archive item is often another
     *   selection of the same songs.
     * - The artist's discographies. Those whose years span the album's come first, since
     *   seeder counts are often stale; then those with peers, most seeded first. The best one
     *   joins the first [PARALLEL_OPENS].
     * - Album results with no seeders listed.
     */
    fun candidates(hits: List<TorrentHit>, album: Album): List<TorrentHit> {
        val titleWords = words(album.title)
        val artistWords = album.artistName?.let(::words).orEmpty()
        val albums = hits.filter { hit ->
            val have = words(hit.title)
            titleWords.all { it in have } && (artistWords.isEmpty() || artistWords.any { it in have })
        }
        fun alive(hit: TorrentHit) = (hit.seeders ?: 0) > 0 || hit.webSeed
        val collections = hits.filter { isCollection(it.title, album) && !endsBefore(it.title, album.year) }
            .sortedWith(
                compareByDescending<TorrentHit> { spans(it.title, album.year) }
                    .thenByDescending { alive(it) }
                    .thenByDescending { it.seeders ?: 0 },
            )
        val seeded = albums.filter { alive(it) && !it.webSeed }.sortedByDescending { it.seeders ?: 0 }
        val webSeeds = albums.filter { it.webSeed }
        val interleaved = (0 until maxOf(seeded.size, webSeeds.size))
            .flatMap { listOfNotNull(webSeeds.getOrNull(it), seeded.getOrNull(it)) }
        // The album's own torrents are often archives or dead, so a discography opens with them.
        val first = interleaved.take(PARALLEL_OPENS - 1) + collections.take(1)
        return (first + interleaved.drop(PARALLEL_OPENS - 1) + collections.drop(1) + albums.filterNot(::alive))
            .distinctBy { it.link }
            .take(MAX_CANDIDATES)
    }

    private companion object {
        const val MAX_TRIES = 9
        const val PARALLEL_OPENS = 3
        const val MAX_CANDIDATES = 16
        const val PROBE_SECS = 8

        /** Live peers a suggested album's torrent needs, at its probe and at each re-check. */
        const val MIN_PEERS = 3
        const val RECHECK_SECS = 10

        /** About what a FLAC track needs to play without waiting. */
        const val FAST_BPS = 128L * 1024

        /** A torrent with peers sends its details in seconds; waiting longer rarely helps. */
        const val OPEN_TIMEOUT_SECS = 30
        const val RETRY_MISSING_MS = 24L * 60 * 60 * 1000
        const val RETRY_FAILED_MS = 10L * 60 * 1000
        val NUMBER = Regex("""^(?:(\d)[-._ ])?(\d{1,3})(?:\D|$)""")
        val DISC = Regex("""(?i)(?:cd|disc|disk)\s*(\d+)""")

        val COLLECTION_WORDS = setOf(
            "discography", "discografia", "discografía", "collection", "colección", "coleccion",
            "anthology", "albums", "albumes", "álbumes", "discos", "discographie", "diskografie",
        )

        fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()

        fun collectionKey(artist: MediaId) = "collection:${artist.value}"

        private val YEAR = Regex("""(?<!\d)(19|20)\d\d(?!\d)""")

        private fun years(title: String) = YEAR.findAll(title).map { it.value.toInt() }.toList()

        /** A title such as "1985-2014" names years that all come before [year]. */
        fun endsBefore(title: String, year: Int?): Boolean {
            val latest = years(title).maxOrNull() ?: return false
            return year != null && latest < year
        }

        /** A title such as "1993-2025" names years from before [year] to after it, or [year] itself. */
        fun spans(title: String, year: Int?): Boolean {
            val named = years(title)
            return year != null && named.isNotEmpty() && named.min() <= year && year <= named.max()
        }

        /** A torrent of the artist's albums: every artist word, and a word such as "discography". */
        fun isCollection(title: String, album: Album): Boolean {
            val artist = album.artistName?.let(::words).orEmpty()
            val have = words(title)
            return artist.isNotEmpty() && artist.all { it in have } && have.any { it in COLLECTION_WORDS }
        }

        /**
         * In a torrent spread over folders, the files in the folder named after the album; else
         * all of them. The fewest other words wins: "1994. Historias" over "Historias (En Vivo)".
         */
        fun albumFiles(audio: List<TorrentFileInfo>, albumTitle: String?): List<TorrentFileInfo> {
            val title = albumTitle?.let(::words)?.filterNot { w -> w.all(Char::isDigit) }?.toSet().orEmpty()
            if (title.isEmpty() || audio.map { it.path.substringBeforeLast('/', "") }.toSet().size < 2) return audio
            fun extra(file: TorrentFileInfo): Int? = file.path.split('/').dropLast(1)
                .map(::words)
                .filter { folder -> title.all { it in folder } }
                .minOfOrNull { folder -> folder.count { w -> w !in title && !w.all(Char::isDigit) } }
            val scored = audio.mapNotNull { file -> extra(file)?.let { file to it } }
            val best = scored.minOfOrNull { it.second } ?: return audio
            return scored.filter { it.second == best }.map { it.first }
        }

        /** Most tracks: an album missing a bonus track still plays. */
        fun needed(tracks: Int) = maxOf(1, (tracks * 6 + 9) / 10)
    }
}
