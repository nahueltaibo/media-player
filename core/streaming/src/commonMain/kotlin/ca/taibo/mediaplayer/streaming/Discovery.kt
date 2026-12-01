package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.ArtistLink
import ca.taibo.mediaplayer.db.ArtistSignals
import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.SuggestedAlbum
import ca.taibo.mediaplayer.db.SuggestionOrigin
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import kotlin.math.pow

/** Totals the background checks keep, to tune the pool size, the daily caps and the track bar. */
enum class DiscoveryTotal { Attempted, Verified, Stalled }

/** Today's searches and resolves against their daily caps, and running totals, kept as settings. */
class DiscoveryLog(private val library: MediaLibrary, private val now: () -> Long) {
    fun searchesToday() = today(SEARCHES)

    fun resolvesToday() = today(RESOLVES)

    fun countSearch() = bump(SEARCHES)

    fun countResolve() = bump(RESOLVES)

    fun total(total: DiscoveryTotal): Long = library.setting(key(total))?.toLongOrNull() ?: 0

    fun count(total: DiscoveryTotal) = count(library, total)

    /** When the candidate pool was last built, or null. */
    fun poolBuiltAt(): Long? = library.setting(POOL_AT)?.toLongOrNull()

    fun poolBuilt() = library.saveSetting(POOL_AT, now().toString())

    // Stored as "<day>:<count>", so a new day starts from zero.
    private fun today(key: String): Int {
        val (day, n) = library.setting(key)?.split(':')?.takeIf { it.size == 2 } ?: return 0
        return if (day.toLongOrNull() == now() / DAY_MS) n.toIntOrNull() ?: 0 else 0
    }

    private fun bump(key: String) = library.saveSetting(key, "${now() / DAY_MS}:${today(key) + 1}")

    companion object {
        private const val SEARCHES = "discovery.searches_today"
        private const val RESOLVES = "discovery.resolves_today"
        private const val POOL_AT = "discovery.pool_at"
        const val DAY_MS = 24L * 60 * 60 * 1000

        private fun key(total: DiscoveryTotal) = "discovery.total.${total.name.lowercase()}"

        fun count(library: MediaLibrary, total: DiscoveryTotal) =
            library.saveSetting(key(total), ((library.setting(key(total))?.toLongOrNull() ?: 0) + 1).toString())
    }
}

/** An artist the user listens to, and how much. */
data class Seed(val artistId: MediaId, val name: String, val affinity: Double)

/**
 * Builds suggestion candidates and checks them against torrent search:
 * - Gaps: albums missing from the library by the artists the user plays most.
 * - Similar: albums by ListenBrainz neighbours of those artists, weighted below gaps.
 *
 * One torrent search per artist tells which candidates are worth a full resolve; those turn
 * Searched, the rest Missing until [MISSING_RETRY_MS] passes.
 */
class Discovery(
    private val library: MediaLibrary,
    private val catalog: MusicCatalog,
    private val streaming: Streaming,
    private val resolver: AlbumResolver,
    private val log: DiscoveryLog,
    private val now: () -> Long,
) {
    /** Rebuilds the pool when it is a day old, then search-checks until the Searched pool is full. */
    suspend fun refresh(stop: () -> Boolean = { false }) {
        val built = log.poolBuiltAt()
        if (built == null || now() - built >= DiscoveryLog.DAY_MS) buildPool(stop)
        searchChecks(stop)
    }

    /** The top artists by [affinity], with their names. */
    fun seeds(limit: Int = GAP_SEEDS): List<Seed> =
        affinity(library.artistSignals(now() - SIGNAL_WINDOW_MS), now()).entries
            .sortedByDescending { it.value }
            .mapNotNull { (id, score) ->
                val name = (library.item(id) as? Artist)?.title ?: return@mapNotNull null
                if (normalized(name) in VARIOUS || normalized(name).isEmpty()) null else Seed(id, name, score)
            }
            .take(limit)

    fun buildPool(stop: () -> Boolean = { false }) {
        val seeds = seeds()
        val top = seeds.maxOfOrNull { it.affinity }?.takeIf { it > 0 } ?: return
        val owned = library.ownedAlbums().map { (artist, title) -> albumKey(artist, title) }.toSet()
        for (seed in seeds) {
            if (stop()) return
            val catalogId = catalogIdOf(seed) ?: continue
            val albums = albumsOf(catalogId) ?: continue
            for (a in albums) {
                val weight = GAP_KINDS[a.kind] ?: continue
                if (albumKey(seed.name, a.title) in owned) continue
                add(a, SuggestionOrigin.Gap, seed, seed.name, catalogId, seed.affinity / top * weight)
            }
        }
        for ((similar, seed, closeness) in similarArtists(seeds, stop)) {
            if (stop()) return
            val albums = albumsOf(similar.mbid)?.filter { it.kind == "Album" }?.take(SIMILAR_ALBUMS) ?: continue
            for (a in albums) {
                if (albumKey(similar.name, a.title) in owned) continue
                add(a, SuggestionOrigin.Similar, seed, similar.name, similar.mbid, seed.affinity / top * closeness * SIMILAR_WEIGHT)
            }
        }
        log.poolBuilt()
    }

    private data class Neighbour(val similar: ca.taibo.mediaplayer.engine.SimilarArtist, val seed: Seed, val closeness: Double)

    /**
     * Up to [SIMILAR_PER_SEED] neighbours of each of the first [SIMILAR_SEEDS] seeds with a
     * MusicBrainz id, leaving out artists the user already has. [closeness] runs 0 to 1.
     */
    private fun similarArtists(seeds: List<Seed>, stop: () -> Boolean): List<Neighbour> {
        val have = library.ownedArtists().map { normalized(it.second) }.toMutableSet()
        seeds.forEach { have += normalized(it.name) }
        val picked = mutableListOf<Neighbour>()
        for (seed in seeds.take(SIMILAR_SEEDS)) {
            if (stop()) break
            val mbid = mbidOf(seed) ?: continue
            val similar = try {
                catalog.similarArtists(mbid)
            } catch (_: CatalogException) {
                continue
            }
            val best = similar.maxOfOrNull { it.score }?.takeIf { it > 0 } ?: 1.0
            var taken = 0
            for (artist in similar) {
                if (taken == SIMILAR_PER_SEED) break
                if (!have.add(normalized(artist.name))) continue
                picked += Neighbour(artist, seed, artist.score / best)
                taken++
            }
        }
        return picked.sortedByDescending { it.seed.affinity * it.closeness }.take(SIMILAR_ARTISTS)
    }

    private fun albumsOf(catalogId: String): List<CatalogAlbum>? = try {
        catalog.artistAlbums(catalogId)
    } catch (_: CatalogException) {
        null
    }

    private fun add(a: CatalogAlbum, origin: SuggestionOrigin, seed: Seed, artist: String, catalogArtistId: String, score: Double) {
        val t = now()
        val s = SuggestedAlbum(
            CatalogIds.album(a.id), a.id, origin, seed.artistId, artist, catalogArtistId, a.title, a.year, a.kind,
            a.coverUrl, score, SuggestionState.Candidate, t, t,
        )
        if (!library.suggest(s) && library.suggestion(s.albumId) != null) library.setSuggestionScore(s.albumId, score)
    }

    /** The seed's catalog id: its own for catalog artists, else the MusicBrainz one an exact name match gave. */
    fun catalogIdOf(seed: Seed): String? = CatalogIds.catalogId(seed.artistId) ?: link(seed)?.catalogId

    /** The seed's MusicBrainz id: its own for `mb:` artists, else from an exact name match. */
    fun mbidOf(seed: Seed): String? =
        if (seed.artistId.value.startsWith("mb:")) CatalogIds.catalogId(seed.artistId) else link(seed)?.mbid

    private fun link(seed: Seed): ArtistLink? {
        val saved = library.artistLink(seed.artistId)
        if (saved != null && (saved.mbid != null || now() - saved.checkedAtMs < LINK_RETRY_MS)) return saved
        val found = try {
            catalog.lookupMusicBrainzArtists(seed.name)
        } catch (_: CatalogException) {
            return saved
        }
        // Two artists of the same name can't be told apart, so neither is taken.
        val mbid = found.filter { normalized(it.name) == normalized(seed.name) }.map { it.id }.distinct().singleOrNull()
        val catalogId = CatalogIds.catalogId(seed.artistId) ?: mbid
        return ArtistLink(mbid, catalogId, now()).also { library.saveArtistLink(seed.artistId, it) }
    }

    /**
     * One torrent search per artist, best candidates first, while fewer than [POOL_TARGET] are
     * Searched and today's [MAX_SEARCHES_PER_DAY] last. An artist whose discography already fit
     * one album needs no search.
     */
    fun searchChecks(stop: () -> Boolean = { false }) {
        val t = now()
        val all = library.suggestions()
        var searched = all.count { it.state == SuggestionState.Searched && t - it.checkedAtMs < SEARCHED_TTL_MS }
        val due = all.filter { due(it, t) }.groupBy { normalized(it.artistName) }.values
            .sortedByDescending { group -> group.maxOf { it.score } }
        for (group in due) {
            if (searched >= POOL_TARGET || stop()) return
            val first = group.first()
            val artistId = CatalogIds.artist(first.catalogArtistId)
            val remembered = resolver.hasCollection(artistId)
            val hits = if (remembered) {
                emptyList()
            } else {
                if (log.searchesToday() >= MAX_SEARCHES_PER_DAY) return
                log.countSearch()
                try {
                    streaming.search(first.artistName, music = true)
                } catch (_: StreamException) {
                    continue
                }
            }
            for (s in group) {
                val album = Album(s.albumId, s.title, artistId, s.artistName, s.year)
                val alive = remembered || resolver.candidates(hits, album).any(::alive)
                library.setSuggestionState(s.albumId, if (alive) SuggestionState.Searched else SuggestionState.Missing, t)
                if (alive) searched++
            }
        }
    }

    companion object {
        const val GAP_SEEDS = 10
        const val SIMILAR_SEEDS = 5
        const val SIMILAR_PER_SEED = 10
        const val SIMILAR_ARTISTS = 30
        const val SIMILAR_ALBUMS = 6
        const val SIMILAR_WEIGHT = 0.6

        /** About how many Searched candidates to keep ready for resolving. */
        const val POOL_TARGET = 10
        const val MAX_SEARCHES_PER_DAY = 40
        const val SEARCHED_TTL_MS = 3 * DiscoveryLog.DAY_MS
        const val MISSING_RETRY_MS = 7 * DiscoveryLog.DAY_MS
        const val HALF_LIFE_MS = 30 * DiscoveryLog.DAY_MS
        private const val SIGNAL_WINDOW_MS = 365 * DiscoveryLog.DAY_MS
        private const val LINK_RETRY_MS = 30 * DiscoveryLog.DAY_MS

        const val LIKE_WEIGHT = 1.0
        const val PLAYLIST_WEIGHT = 0.5
        const val KEPT_WEIGHT = 3.0

        /** Studio albums first; EPs count for less and singles not at all. */
        private val GAP_KINDS = mapOf("Album" to 1.0, "EP" to 0.4)
        private val VARIOUS = setOf("variousartists", "various", "va", "variosartistas", "varios")

        /** Plays fade with a [HALF_LIFE_MS] half-life; likes, playlist entries and kept albums add on. */
        fun affinity(signals: ArtistSignals, nowMs: Long): Map<MediaId, Double> {
            val score = HashMap<MediaId, Double>()
            fun add(id: MediaId, v: Double) {
                score[id] = (score[id] ?: 0.0) + v
            }
            signals.playTimes.forEach { (id, times) ->
                times.forEach { add(id, 0.5.pow((nowMs - it).coerceAtLeast(0).toDouble() / HALF_LIFE_MS)) }
            }
            signals.likes.forEach { (id, n) -> add(id, n * LIKE_WEIGHT) }
            signals.playlistEntries.forEach { (id, n) -> add(id, n * PLAYLIST_WEIGHT) }
            signals.keptAlbums.forEach { (id, n) -> add(id, n * KEPT_WEIGHT) }
            return score
        }

        fun due(s: SuggestedAlbum, nowMs: Long) = when (s.state) {
            SuggestionState.Candidate -> true
            SuggestionState.Searched -> nowMs - s.checkedAtMs >= SEARCHED_TTL_MS
            SuggestionState.Missing -> nowMs - s.checkedAtMs >= MISSING_RETRY_MS
            SuggestionState.Verified, SuggestionState.Stale -> false
        }

        /** Search seeder counts are stale, so this only says the torrent may be worth opening. */
        fun alive(hit: TorrentHit) = (hit.seeders ?: 0) > 0 || hit.webSeed

        /** Lowercase letters and digits only, so "AC/DC" and "ACDC" meet. */
        fun normalized(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

        fun albumKey(artist: String?, title: String) = normalized(artist.orEmpty()) + "|" + normalized(title)
    }
}
