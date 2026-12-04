package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.streaming.BackgroundRun
import ca.taibo.mediaplayer.streaming.CatalogIds
import ca.taibo.mediaplayer.streaming.FakeFiles
import ca.taibo.mediaplayer.streaming.FakeStreaming
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.db.ArtistSignals
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.SuggestedAlbum
import ca.taibo.mediaplayer.db.SuggestionOrigin
import ca.taibo.mediaplayer.db.SuggestionState
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogAlbumDetail
import ca.taibo.mediaplayer.engine.CatalogArtist
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogTrack
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.engine.SimilarArtist
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.engine.NetworkHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeCatalog : MusicCatalog {
    val albums = mutableMapOf<String, List<CatalogAlbum>>()
    val details = mutableMapOf<String, CatalogAlbumDetail>()
    val lookups = mutableMapOf<String, List<CatalogArtist>>()
    val similar = mutableMapOf<String, List<SimilarArtist>>()
    var lookedUp = 0

    override fun searchArtists(query: String) = error("Discovery must not use the user's search")

    override fun artistAlbums(artistId: String) = albums[artistId] ?: throw CatalogException("unknown")

    override fun album(albumId: String) = details[albumId] ?: throw CatalogException("unknown")

    override fun lookupMusicBrainzArtists(query: String): List<CatalogArtist> {
        lookedUp++
        return lookups[query].orEmpty()
    }

    override fun similarArtists(mbid: String) = similar[mbid].orEmpty()
}

class DiscoveryTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val catalog = FakeCatalog()
    private var clock = 100 * DiscoveryLog.DAY_MS
    private val sources = SourceResolver(library, engine, FakeFiles()) { clock }

    /** While true, probes and re-checks wait until cancelled, as a slow swarm keeps them waiting. */
    private var slow = false
    private val resolver = AlbumResolver(library, engine, sources, { clock }, wait = { if (slow) awaitCancellation() }, opening = EmptyCoroutineContext)
    private val log = DiscoveryLog(library) { clock }
    private val discovery = Discovery(library, catalog, engine, resolver, log) { clock }
    private val allowed = MutableStateFlow(true)
    private val busy = mutableSetOf<String>()
    private val pre = PreResolver(library, catalog, resolver, discovery, log, allowed, { busy.toSet() }) { clock }
        .also { it.setEnabled(true) }

    private val glenn = Artist(MediaId("dz:artist:1"), "Glenn Miller")
    private val owned = Album(MediaId("dz:album:10"), "Moonlight Serenade", glenn.id, glenn.title)
    private val ownedTrack = Track(MediaId("dz:track:10:1"), "Moonlight Serenade", glenn.id, glenn.title, owned.id, owned.title)

    private fun album(id: String, title: String, kind: String = "Album", year: Int? = 1940) = CatalogAlbum(id, title, year, kind, "https://c/$id")

    /** Glenn Miller, played and owned, with one album of theirs in the library. */
    private fun listener() {
        listOf(glenn, owned, ownedTrack).forEach { library.upsert(it, 1) }
        library.addSource(ownedTrack.id, StoredSource(MediaSource.UserFile("/m/1.flac"), 1, false, 1))
        repeat(3) { library.recordPlay(ownedTrack.id, clock - it) }
        catalog.albums["dz:1"] = listOf(
            album("dz:10", "Moonlight Serenade"),
            album("dz:11", "In the Mood"),
            album("dz:12", "Tuxedo Junction", kind = "EP"),
            album("dz:13", "Chattanooga", kind = "Single"),
        )
    }

    private fun hit(title: String, seeders: Int?) = TorrentHit(title, "magnet:$title", null, null, seeders, false, 0)

    @Test
    fun recentPlaysWeighMoreAndLikesAddOn() {
        val a = MediaId("a")
        val b = MediaId("b")
        val c = MediaId("c")
        val now = 1_000 * DiscoveryLog.DAY_MS
        val score = Discovery.affinity(
            ArtistSignals(
                playTimes = mapOf(a to listOf(now), b to listOf(now - Discovery.HALF_LIFE_MS, now - Discovery.HALF_LIFE_MS)),
                likes = mapOf(c to 2),
                playlistEntries = mapOf(a to 2),
                keptAlbums = mapOf(b to 1),
            ),
            now,
        )
        assertEquals(1.0 + 2 * Discovery.PLAYLIST_WEIGHT, score.getValue(a), 1e-9)
        assertEquals(0.5 + 0.5 + Discovery.KEPT_WEIGHT, score.getValue(b), 1e-9)
        assertEquals(2 * Discovery.LIKE_WEIGHT, score.getValue(c), 1e-9)
    }

    @Test
    fun gapsAreTheArtistsAlbumsTheUserLacks() {
        listener()
        discovery.buildPool()
        val pool = library.suggestions().associateBy { it.title }
        assertEquals(setOf("In the Mood", "Tuxedo Junction"), pool.keys)
        val mood = pool.getValue("In the Mood")
        assertEquals(MediaId("dz:album:11"), mood.albumId)
        assertEquals("dz:11", mood.catalogId)
        assertEquals(SuggestionOrigin.Gap, mood.origin)
        assertEquals(SuggestionState.Candidate, mood.state)
        assertTrue(mood.score > pool.getValue("Tuxedo Junction").score)
        // Browsing still shows only what the user has.
        assertEquals(listOf(owned), kotlinx.coroutines.runBlocking { library.albums().first() })
    }

    @Test
    fun similarArtistsComeThroughAnExactMusicBrainzMatchAndWeighLess() {
        listener()
        catalog.lookups["Glenn Miller"] = listOf(
            CatalogArtist(MBID, "Glenn Miller", null, null),
            CatalogArtist("other", "Glenn Miller Orchestra", null, null),
        )
        catalog.similar[MBID] = listOf(
            SimilarArtist(SHAW, "Artie Shaw", 100.0),
            SimilarArtist("x", "Glenn Miller", 90.0),
            SimilarArtist(GOODMAN, "Benny Goodman", 50.0),
        )
        catalog.albums[SHAW] = listOf(album("s1", "Begin the Beguine"), album("s2", "Live", kind = "Single"))
        catalog.albums[GOODMAN] = listOf(album("b1", "Sing Sing Sing"))
        discovery.buildPool()

        assertEquals(MBID, library.artistLink(glenn.id)?.mbid)
        val pool = library.suggestions().associateBy { it.title }
        val shaw = pool.getValue("Begin the Beguine")
        assertEquals(SuggestionOrigin.Similar, shaw.origin)
        assertEquals(MediaId("mb:album:s1"), shaw.albumId)
        assertEquals(SHAW, shaw.catalogArtistId)
        assertEquals(Discovery.SIMILAR_WEIGHT, shaw.score, 1e-9)
        assertEquals(Discovery.SIMILAR_WEIGHT * 0.5, pool.getValue("Sing Sing Sing").score, 1e-9)
        assertFalse("Live" in pool)
        // The link is cached: a second build doesn't ask again.
        discovery.buildPool()
        assertEquals(1, catalog.lookedUp)
    }

    @Test
    fun anAmbiguousNameMapsToNothing() {
        listener()
        catalog.lookups["Glenn Miller"] = listOf(CatalogArtist("m1", "Glenn Miller", null, null), CatalogArtist("m2", "Glenn Miller", null, null))
        discovery.buildPool()
        assertNull(library.artistLink(glenn.id)?.mbid)
    }

    @Test
    fun localArtistsGetGapsThroughTheirMusicBrainzId() {
        val local = Artist(MediaId("local:artist:abc"), "Soda Stereo")
        val a = Album(MediaId("local:album:1"), "Signos", local.id, local.title)
        val t = Track(MediaId("local:track:1"), "Persiana Americana", local.id, local.title, a.id, a.title)
        listOf(local, a, t).forEach { library.upsert(it, 1) }
        library.addSource(t.id, StoredSource(MediaSource.UserFile("/m/2.flac"), 1, false, 1))
        library.recordPlay(t.id, clock)
        catalog.lookups["Soda Stereo"] = listOf(CatalogArtist(MBID, "Soda Stereo", null, null))
        catalog.albums[MBID] = listOf(album("g-signos", "Signos"), album("g-dynamo", "Dynamo"))
        discovery.buildPool()
        assertEquals(listOf("Dynamo"), library.suggestions().map { it.title })
        assertEquals(MBID, library.artistLink(local.id)?.catalogId)
    }

    @Test
    fun oneSearchPerArtistMarksWhatALiveHitCovers() {
        listener()
        discovery.buildPool()
        engine.hits = listOf(hit("Glenn Miller - In the Mood (1940)", 4), hit("Glenn Miller - Tuxedo Junction", 0))
        discovery.searchChecks()
        assertEquals(1, engine.searches)
        assertEquals(1, log.searchesToday())
        val pool = library.suggestions().associateBy { it.title }
        assertEquals(SuggestionState.Searched, pool.getValue("In the Mood").state)
        assertEquals(SuggestionState.Missing, pool.getValue("Tuxedo Junction").state)

        // Missing albums are looked at again only after a week.
        discovery.searchChecks()
        assertEquals(1, engine.searches)
        clock += Discovery.MISSING_RETRY_MS
        discovery.searchChecks()
        assertEquals(2, engine.searches)
    }

    @Test
    fun aRememberedDiscographySpanningTheAlbumsNeedsNoSearch() {
        listener()
        discovery.buildPool()
        library.saveSetting("collection:${glenn.id.value}", "magnet:disco\nGlenn Miller Discography 1935-1944")
        discovery.searchChecks()
        assertEquals(0, engine.searches)
        assertTrue(library.suggestions().all { it.state == SuggestionState.Searched })
    }

    @Test
    fun aRememberedDiscographyWithoutYearsStillNeedsASearch() {
        listener()
        discovery.buildPool()
        library.saveSetting("collection:${glenn.id.value}", "magnet:disco\nGlenn Miller Discography")
        discovery.searchChecks()
        assertEquals(1, engine.searches)
        assertTrue(library.suggestions().all { it.state == SuggestionState.Missing })
    }

    @Test
    fun theDailySearchCapHolds() {
        listener()
        discovery.buildPool()
        repeat(Discovery.MAX_SEARCHES_PER_DAY) { log.countSearch() }
        discovery.searchChecks()
        assertEquals(0, engine.searches)
        assertTrue(library.suggestions().all { it.state == SuggestionState.Candidate })
    }

    @Test
    fun anEmptyOrStoppedBuildDoesntRepeatAtOnce() {
        discovery.buildPool()
        assertEquals(clock, log.poolBuiltAt())
        listener()
        discovery.buildPool(stop = { true })
        assertTrue(clock - log.poolBuiltAt()!! < DiscoveryLog.DAY_MS)
        assertTrue(clock - log.poolBuiltAt()!! > 0)
    }

    @Test
    fun similarArtistsWalkPastSeedsWithoutAMusicBrainzId() {
        // Six seeds; only the last has an MBID, and it still counts as one of the five.
        (1..6).forEach { n ->
            val a = Artist(MediaId("dz:artist:s$n"), "Seed $n")
            val al = Album(MediaId("dz:album:s$n"), "Own $n", a.id, a.title)
            val t = Track(MediaId("dz:track:s$n"), "T$n", a.id, a.title, al.id, al.title)
            listOf(a, al, t).forEach { library.upsert(it, 1) }
            library.addSource(t.id, StoredSource(MediaSource.UserFile("/m/s$n.flac"), 1, false, 1))
            repeat(10 - n) { library.recordPlay(t.id, clock) }
        }
        catalog.lookups["Seed 6"] = listOf(CatalogArtist(MBID, "Seed 6", null, null))
        catalog.similar[MBID] = listOf(SimilarArtist(SHAW, "Artie Shaw", 1.0))
        catalog.albums[SHAW] = listOf(album("s1", "Begin the Beguine"))
        discovery.buildPool()
        assertEquals(listOf("Begin the Beguine"), library.suggestions().map { it.title })
    }

    // Pre-resolving.

    private val detail = CatalogAlbumDetail(
        id = "g1", title = "Moonlight Serenade", artistId = "a1", artistName = "Glenn Miller", year = 1994,
        coverUrl = "https://covers/g1",
        tracks = listOf(
            CatalogTrack("r1", "Moonlight Serenade", 1, 1, 200_000, "Glenn Miller"),
            CatalogTrack("r2", "In the Mood", 1, 2, 180_000, "Glenn Miller"),
            CatalogTrack("r3", "Pennsylvania 6-5000", 1, 3, 190_000, "Glenn Miller"),
            CatalogTrack("r4", "Tuxedo Junction", 1, 4, 190_000, "Glenn Miller"),
            CatalogTrack("r5", "String of Pearls", 1, 5, 190_000, "Glenn Miller"),
        ),
    )

    private fun torrent(hash: String, titles: List<String>) = TorrentInfo(
        hash, "Glenn Miller - Moonlight Serenade",
        titles.mapIndexed { i, t -> TorrentFileInfo(i, "${i + 1} - $t.flac", 100, audio = true, video = false) },
    )

    private val allTitles = detail.tracks.map { it.title }

    private fun searched(id: String = "g1", score: Double = 1.0, artist: String = "Glenn Miller"): SuggestedAlbum {
        val s = SuggestedAlbum(
            CatalogIds.album(id), id, SuggestionOrigin.Gap, glenn.id, artist, "a1", "Moonlight Serenade", 1994, "Album",
            "https://covers/$id", score, SuggestionState.Searched, clock, clock,
        )
        assertTrue(library.suggest(s))
        return s
    }

    private fun offer(t: TorrentInfo) {
        engine.torrentsByLink["magnet:${t.infoHash}"] = t
        engine.hits = listOf(TorrentHit("Glenn Miller - Moonlight Serenade", "magnet:${t.infoHash}", null, null, 9, false, 0))
    }

    @Test
    fun aFastTorrentWithPeersIsVerifiedThenLeavesTheEngine() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        pre.run()

        assertEquals(SuggestionState.Verified, library.suggestion(s.albumId)?.state)
        assertNull(engine.added["h1"])
        assertNotNull(library.torrent("h1"))
        val track = library.children(s.albumId).first()
        assertEquals(PlaySource.Stream("h1", 0), sources.playable(track.id))
        assertTrue(library.albums().first().isEmpty())
        assertEquals(listOf(s.albumId), pre.row().map { it.albumId })
        assertEquals(1, log.resolvesToday())
        // The resolver's own album and artist searches count against the daily cap.
        assertEquals(2, log.searchesToday())
        assertEquals(1, log.total(DiscoveryTotal.Verified))
        // A play adds it back from the stored link.
        assertEquals("h1", sources.ensureAdded("h1").infoHash)
    }

    @Test
    fun fewerThanThreePeersIsNotEnough() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        engine.peers["h1"] = 2
        pre.run()
        assertEquals(SuggestionState.Missing, library.suggestion(s.albumId)?.state)
        assertTrue(pre.row().isEmpty())
        assertTrue(engine.added.isEmpty())
    }

    @Test
    fun mostTracksAreNotEnough() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles.take(3)))
        pre.run()
        assertEquals(SuggestionState.Missing, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun nothingRunsWhenNotAllowedOrTurnedOff() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        allowed.value = false
        pre.run()
        assertEquals(SuggestionState.Searched, library.suggestion(s.albumId)?.state)
        allowed.value = true
        pre.setEnabled(false)
        pre.run()
        assertEquals(0, engine.searches)
        assertFalse(PreResolver(library, catalog, resolver, discovery, log, allowed, { emptySet() }) { clock }.enabled.value)
    }

    @Test
    fun backgroundChecksStartSwitchedOffAndShowOnlyDownloadedAlbumsThen() = runTest {
        val fresh = openMediaLibrary(null)
        val off = PreResolver(fresh, catalog, resolver, discovery, DiscoveryLog(fresh) { clock }, allowed, { emptySet() }) { clock }
        assertFalse(off.enabled.value)
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        pre.run()
        pre.setEnabled(false)
        assertTrue(pre.row().isEmpty())
        val track = library.children(s.albumId).first()
        library.addSource(track.id, StoredSource(MediaSource.CachedFile("/cache/1"), 1, false, clock))
        assertEquals(listOf(s.albumId), pre.row().map { it.albumId })
    }

    @Test
    fun losingTheNetworkCancelsARunningResolve() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        slow = true
        val job = launch { pre.run() }
        runCurrent()
        assertNotNull(engine.added["h1"])
        allowed.value = false
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(SuggestionState.Searched, library.suggestion(s.albumId)?.state)
        assertTrue(engine.added.isEmpty())
        // Nothing streams from it, so its stored link goes too.
        assertNull(library.torrent("h1"))
    }

    @Test
    fun aUserOpeningTheSameAlbumKeepsItsTorrentAndEndsTheRun() = runTest {
        catalog.details["g1"] = detail
        catalog.details["g3"] = detail.copy(id = "g3")
        val s = searched()
        val next = searched("g3", score = 0.5, artist = "Someone Else")
        offer(torrent("h1", allTitles))
        slow = true
        val job = launch { pre.run() }
        runCurrent()
        assertNotNull(engine.added["h1"])

        slow = false
        val album = library.item(s.albumId) as Album
        resolver.resolve(album, library.children(s.albumId).filterIsInstance<Track>())
        runCurrent()
        assertTrue(job.isCompleted)
        assertNotNull(engine.added["h1"])
        assertNotNull(library.torrent("h1"))
        assertEquals(PlaySource.Stream("h1", 0), sources.playable(library.children(s.albumId).first().id))
        // The cancelled run didn't go on to the next album.
        assertEquals(SuggestionState.Searched, library.suggestion(next.albumId)?.state)
    }

    @Test
    fun torrentsOfARunAUserCallCancelledGoOnceTheCallEnds() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        slow = true
        val job = launch { pre.run() }
        runCurrent()
        assertNotNull(engine.added["h1"])

        slow = false
        val (album, tracks) = library.saveCatalogAlbum(detail.copy(id = "g2"), clock)
        engine.torrentsByLink["magnet:h2"] = torrent("h2", allTitles)
        engine.hits = listOf(TorrentHit("Glenn Miller - Moonlight Serenade", "magnet:h2", null, null, 9, false, 0))
        resolver.resolve(album, tracks)
        runCurrent()
        assertTrue(job.isCompleted)
        assertNull(engine.added["h1"])
        assertNull(library.torrent("h1"))
        assertNotNull(engine.added["h2"])
        assertEquals(SuggestionState.Searched, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun aResolveWithNothingToDoLeavesTheBackgroundAlone() = runTest {
        catalog.details["g1"] = detail
        searched()
        offer(torrent("h1", allTitles))
        slow = true
        val job = launch { pre.run() }
        runCurrent()
        val (album, tracks) = library.saveCatalogAlbum(detail.copy(id = "g9"), clock)
        library.saveFinding(album.id, ca.taibo.mediaplayer.db.Finding(found = false, infoHash = null, checkedAtMs = clock))
        resolver.resolve(album, tracks)
        runCurrent()
        assertFalse(job.isCompleted)
        job.cancel()
    }

    @Test
    fun aSearchWithNothingToProbeChargesSearchesOnly() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        pre.run()
        assertEquals(2, log.searchesToday())
        assertEquals(0, log.resolvesToday())
        assertEquals(SuggestionState.Missing, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun anErrorLeavesTheStateAndTheRunGoesOn() = runTest {
        catalog.details["g1"] = detail
        catalog.details["g2"] = detail.copy(id = "g2")
        val broken = searched()
        val fine = searched("g2", score = 0.5, artist = "Someone Else")
        offer(torrent("h1", allTitles))
        var failures = 1
        engine.matchHook = { if (failures-- > 0) error("engine broke") }
        pre.run()
        assertEquals(SuggestionState.Searched, library.suggestion(broken.albumId)?.state)
        assertEquals(SuggestionState.Verified, library.suggestion(fine.albumId)?.state)
    }

    @Test
    fun aUserResolveDoesntWaitForABackgroundOne() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        slow = true
        var outcome: Result<Boolean>? = null
        val (bgAlbum, bgTracks) = library.saveCatalogAlbum(detail, clock)
        launch { outcome = runCatching { resolver.preResolve(bgAlbum, bgTracks, BackgroundRun { }) } }
        runCurrent()
        assertNull(outcome)

        slow = false
        val other = detail.copy(id = "g2")
        val (album, tracks) = library.saveCatalogAlbum(other, clock)
        engine.torrentsByLink["magnet:h2"] = torrent("h2", allTitles)
        engine.hits = listOf(TorrentHit("Glenn Miller - Moonlight Serenade", "magnet:h2", null, null, 9, false, 0))
        val known = resolver.resolve(album, tracks)
        assertTrue((known as AlbumAvailability.Known).tracks.values.all { it == TrackAvailability.ReadyToStream })
        runCurrent()
        assertTrue(outcome?.exceptionOrNull() is CancellationException)
        assertEquals(SuggestionState.Searched, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun cleanUpLeavesTorrentsOthersAddedMeanwhile() = runTest {
        catalog.details["g1"] = detail
        searched()
        offer(torrent("h1", allTitles))
        val keeper = torrent("k1", allTitles)
        engine.onSearch = { engine.added["k1"] = keeper }
        pre.run()
        assertNull(engine.added["h1"])
        assertNotNull(engine.added["k1"])
    }

    @Test
    fun resolvesStayWithinTheRunAndDailyBudgets() = runTest {
        val ids = (1..12).map { "g$it" }
        ids.forEachIndexed { i, id ->
            catalog.details[id] = detail.copy(id = id)
            searched(id, score = 100.0 - i, artist = "Artist $i")
        }
        // Each resolve probes a torrent with too few peers, so it is spent without filling the row.
        offer(torrent("h1", allTitles))
        engine.peers["h1"] = 1
        pre.run()
        assertEquals(PreResolver.RESOLVES_PER_RUN, log.resolvesToday())
        repeat(3) { pre.run() }
        assertEquals(PreResolver.RESOLVES_PER_DAY, log.resolvesToday())
        assertEquals(2, library.suggestions(SuggestionState.Searched).size)
        assertEquals("g11", library.suggestions(SuggestionState.Searched).first().catalogId)
    }

    @Test
    fun theRowTakesTwoPerArtist() = runTest {
        listOf("g1", "g2", "g3").forEach { id ->
            catalog.details[id] = detail.copy(id = id)
            searched(id)
        }
        listOf("g1", "g2", "g3").forEach {
            library.saveCatalogAlbum(detail.copy(id = it), clock)
            library.setSuggestionState(CatalogIds.album(it), SuggestionState.Verified, clock)
        }
        assertEquals(2, pre.row().size)
    }

    @Test
    fun aRecheckWithoutPeersTurnsStaleAndPeersBringItBack() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        pre.run()
        clock += PreResolver.RECHECK_AFTER_MS
        engine.peers["h1"] = 1
        pre.run()
        assertEquals(SuggestionState.Stale, library.suggestion(s.albumId)?.state)
        assertTrue(pre.row().isEmpty())

        clock += PreResolver.STALE_RETRY_MS
        engine.peers["h1"] = 5
        pre.run()
        assertEquals(SuggestionState.Verified, library.suggestion(s.albumId)?.state)
        assertEquals(clock, library.suggestion(s.albumId)?.checkedAtMs)
        assertTrue(engine.added.isEmpty())
    }

    @Test
    fun aStallWithNoOtherTorrentMakesTheSuggestionStale() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        pre.run()
        val track = library.children(s.albumId).first()
        assertFalse(resolver.replace(track.id, "h1"))
        assertEquals(SuggestionState.Stale, library.suggestion(s.albumId)?.state)
        assertEquals(1, log.total(DiscoveryTotal.Stalled))
    }

    @Test
    fun aStallMovingToATorrentWithFewPeersMakesItStale() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        engine.torrentsByLink["magnet:h1"] = torrent("h1", allTitles)
        engine.torrentsByLink["magnet:h2"] = torrent("h2", allTitles)
        engine.hits = listOf(
            TorrentHit("Glenn Miller - Moonlight Serenade", "magnet:h1", null, null, 9, false, 0),
            TorrentHit("Glenn Miller - Moonlight Serenade FLAC", "magnet:h2", null, null, 3, false, 0),
        )
        pre.run()
        engine.peers["h2"] = 1
        val track = library.children(s.albumId).first()
        assertTrue(resolver.replace(track.id, "h1"))
        assertEquals(SuggestionState.Stale, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun aStallWithAnotherTorrentKeepsItVerified() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        val first = torrent("h1", allTitles)
        val second = torrent("h2", allTitles)
        engine.torrentsByLink["magnet:h1"] = first
        engine.torrentsByLink["magnet:h2"] = second
        engine.hits = listOf(
            TorrentHit("Glenn Miller - Moonlight Serenade", "magnet:h1", null, null, 9, false, 0),
            TorrentHit("Glenn Miller - Moonlight Serenade FLAC", "magnet:h2", null, null, 3, false, 0),
        )
        pre.run()
        val track = library.children(s.albumId).first()
        val playing = (sources.playable(track.id) as PlaySource.Stream).infoHash
        assertTrue(resolver.replace(track.id, playing))
        assertEquals(SuggestionState.Verified, library.suggestion(s.albumId)?.state)
    }

    @Test
    fun playingTorrentsSurviveTheCleanUp() = runTest {
        catalog.details["g1"] = detail
        searched()
        offer(torrent("h1", allTitles))
        busy += "h1"
        pre.run()
        assertNotNull(engine.added["h1"])
    }

    @Test
    fun keepingASuggestionOfflineMakesItTheUsers() = runTest {
        catalog.details["g1"] = detail
        val s = searched()
        offer(torrent("h1", allTitles))
        pre.run()
        library.setKept(OfflineKey.album(s.albumId), true, clock)
        assertNull(library.suggestion(s.albumId))
        assertEquals(listOf(s.albumId), library.albums().first().map { it.id })
        assertTrue(pre.row().isEmpty())
    }

    private companion object {
        const val MBID = "83d91898-7763-47d7-b03b-b92132375c47"
        const val SHAW = "a74b1b7f-71a5-4011-9441-d0b5e4122711"
        const val GOODMAN = "5b11f4ce-a62d-471e-81fc-a69a8278c7da"
    }
}
