package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.FakeFiles
import ca.taibo.mediaplayer.streaming.FakeStreaming
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.streaming.isTooShort
import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.ExternalIds
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.VideoState
import ca.taibo.mediaplayer.playback.UnavailablePlayer
import ca.taibo.mediaplayer.playback.VideoPlayback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.Volatile
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class Catalog : VideoCatalog {
    var down = false

    override fun searchMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun searchShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun movie(id: Long): MovieDetail {
        if (down) throw CatalogException("down")
        return MovieDetail(id, "Night of the Living Dead", null, 1968, null, null, null, 96, emptyList(), emptyList(), null)
    }

    override fun show(id: Long): ShowDetail {
        if (down) throw CatalogException("down")
        return ShowDetail(id, "Sherlock Holmes", null, 1954, null, null, null, emptyList(), emptyList(), null, emptyList())
    }

    override fun season(showId: Long, number: Int) = SeasonDetail(1, number, "Season $number", null, null, emptyList())

    override fun trending(kind: VideoKind) = emptyList<VideoHit>()

    override fun externalIds(kind: VideoKind, id: Long) = ExternalIds(null, null)
}

class VideoStreamsTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val files = FakeFiles()
    @Volatile
    private var clock = 1_000L
    private val sources = SourceResolver(library, engine, files) { clock }
    private val catalog = Catalog()
    private val allowed = MutableStateFlow(true)
    private val resolver = StreamingVideoResolver(
        library, engine, sources, { catalog }, { clock }, allowed, opening = EmptyCoroutineContext,
    )

    private val movie = VideoTarget(10, null)
    private fun episode(n: Int, season: Int = 1) = VideoTarget(20, null, season, n)

    private fun hit(title: String, link: String, seeders: Int = 20) = TorrentHit(title, link, null, null, seeders, false, 0)

    private fun video(i: Int, path: String, mb: Long = 500) = TorrentFileInfo(i, path, mb * 1_000_000, audio = false, video = true)

    private val pack = TorrentInfo(
        "pack", "Sherlock.Holmes.S01.720p",
        listOf(video(0, "Sherlock.Holmes.S01E01.mkv"), video(1, "Sherlock.Holmes.S01E02.mkv"), video(2, "Sherlock.Holmes.S01E03.mkv")),
    )

    @Test
    fun aMovieResolvesToTheLargestFileOfTheBestFit() = runTest {
        engine.byQuery["Night of the Living Dead 1968"] = listOf(
            hit("Night of the Living Dead 1968 1080p", "magnet:dead", seeders = 90),
            hit("Night of the Living Dead 1968 720p", "magnet:good"),
        )
        engine.torrentsByLink["magnet:good"] = TorrentInfo(
            "good", "Night of the Living Dead 1968 720p",
            listOf(video(0, "Sample/sample.mkv", 20), video(1, "Night of the Living Dead.mkv", 900)),
        )

        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(movie))

        assertEquals(PlaySource.Stream("good", 1), sources.playable(TmdbIds.movie(10)))
        val states = resolver.versions(movie).associate { it.link to it.state }
        assertEquals(mapOf("magnet:dead" to CandidateState.Unreachable, "magnet:good" to CandidateState.Chosen), states)
        // Remembered: the next play doesn't search.
        val searches = engine.searches
        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(movie))
        assertEquals(searches, engine.searches)
    }

    @Test
    fun noMatchIsNotFoundAndIsntSearchedAgainAtOnce() = runTest {
        engine.hits = listOf(hit("Something Else 1968 1080p", "magnet:x"))

        assertEquals(VideoAvailability.NotFound, resolver.resolve(movie))
        assertEquals(VideoAvailability.NotFound, resolver.known(movie))
        val searches = engine.searches
        assertEquals(VideoAvailability.NotFound, resolver.resolve(movie))
        assertEquals(searches, engine.searches)
    }

    @Test
    fun withoutTmdbNothingIsSearchedAndPlayIsNotAvailable() = runTest {
        catalog.down = true
        assertEquals(VideoAvailability.NotFound, resolver.resolve(movie))
        assertEquals(0, engine.searches)
    }

    @Test
    fun anEpisodeFromASeasonPackLetsTheNextOnePlayWithNoSearch() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock Holmes S01E02 720p", "magnet:single", seeders = 90),
            hit("Sherlock.Holmes.S01.720p", "magnet:pack"),
        )
        engine.torrentsByLink["magnet:pack"] = pack

        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(episode(2)))
        assertEquals(listOf("Sherlock Holmes S01"), engine.queries)
        assertEquals(PlaySource.Stream("pack", 1), sources.playable(TmdbIds.episode(20, 1, 2)))

        assertEquals(VideoAvailability.ReadyToStream, resolver.known(episode(3)))
        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(episode(3)))
        assertEquals(PlaySource.Stream("pack", 2), sources.playable(TmdbIds.episode(20, 1, 3)))
        assertEquals(1, engine.searches)
        // The episode's own search list is empty; Choose another version lists the season's.
        assertEquals(listOf("magnet:pack"), resolver.versions(episode(3)).map { it.link })
    }

    @Test
    fun anEpisodeMissingFromThePackSearchesTheSingleEpisode() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock.Holmes.S01.720p", "magnet:pack"))
        engine.byQuery["Sherlock Holmes S01E05"] = listOf(hit("Sherlock Holmes S01E05 1080p", "magnet:e5"))
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:e5"] = TorrentInfo("e5", "Sherlock Holmes S01E05 1080p", listOf(video(0, "Sherlock.Holmes.S01E05.mkv")))
        resolver.resolve(episode(1))
        engine.queries.clear()

        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(episode(5)))

        assertEquals(listOf("Sherlock Holmes S01E05"), engine.queries)
        assertEquals(PlaySource.Stream("e5", 0), sources.playable(TmdbIds.episode(20, 1, 5)))
        assertEquals(PlaySource.Stream("pack", 0), sources.playable(TmdbIds.episode(20, 1, 1)))
    }

    @Test
    fun preResolveLooksForPacksOnlyAndLeavesTheEngineAsItWas() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock Holmes S01E02 720p", "magnet:single"))
        engine.torrentsByLink["magnet:single"] = TorrentInfo("single", "x", listOf(video(0, "Sherlock.Holmes.S01E02.mkv")))

        assertNull(resolver.preResolve(episode(2)))
        assertEquals(listOf("Sherlock Holmes S01", "Sherlock Holmes Season 1"), engine.queries)
        assertTrue(engine.added.isEmpty())

        engine.queries.clear()
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock.Holmes.S01.720p", "magnet:pack"))
        engine.torrentsByLink["magnet:pack"] = pack
        clock += 25L * 60 * 60 * 1000
        assertEquals(VideoAvailability.ReadyToStream, resolver.preResolve(episode(2)))
        // Found, but not kept open: Play adds it again from its saved link.
        assertFalse("pack" in engine.added)
        assertEquals("magnet:pack", library.torrent("pack")?.link)

        allowed.value = false
        assertNull(resolver.preResolve(movie))
    }

    @Test
    fun chooseAnotherVersionMovesTheEpisodeToTheChosenTorrent() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack"),
            hit("Sherlock Holmes S01E02 1080p", "magnet:single"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:single"] = TorrentInfo("single", "x", listOf(video(0, "Sherlock.Holmes.S01E02.1080p.mkv")))
        resolver.resolve(episode(2))

        assertNull(resolver.choose(episode(2), "magnet:single"))

        assertEquals(PlaySource.Stream("single", 0), sources.playable(TmdbIds.episode(20, 1, 2)))
        assertEquals(PlaySource.Stream("pack", 2), sources.playable(TmdbIds.episode(20, 1, 3)))
        val chosen = resolver.versions(episode(2)).filter { it.state == CandidateState.Chosen }.map { it.link }
        assertEquals(listOf("magnet:single"), chosen)
    }

    @Test
    fun aStalledEpisodeMovesToAnotherTorrent() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        resolver.resolve(episode(2))

        assertTrue(resolver.replace(TmdbIds.episode(20, 1, 2), "pack"))

        assertEquals(PlaySource.Stream("pack2", 1), sources.playable(TmdbIds.episode(20, 1, 2)))
        assertFalse(resolver.replace(MediaId("local:x"), "pack"))
    }

    @Test
    fun aFinishedEpisodePlaysFromTheCacheOffline() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock.Holmes.S01.720p", "magnet:pack"))
        engine.torrentsByLink["magnet:pack"] = pack
        resolver.resolve(episode(1))
        val id = TmdbIds.episode(20, 1, 1)
        val item = TmdbIds.episodeItem(20, "Sherlock Holmes", 1, 1, "The Case", 26, null, null)
        assertEquals(id, item.id)
        val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { clock }), { clock })

        follower.step(VideoState(item, playing = true, positionMs = 5_000))
        assertEquals(listOf("pack" to 0), engine.played)
        engine.progress["pack" to 0] = pack.files[0].sizeBytes
        follower.collect()

        // Offline: no engine at all, and the episode still plays from the cache.
        val offline = SourceResolver(library, null, files) { clock }
        val local = offline.playable(id)
        assertTrue(local is PlaySource.Local && files.exists(local.path))
        assertEquals(VideoAvailability.Downloaded, resolver.known(episode(1)))
    }

    @Test
    fun evictionKeepsThePlayingEpisodeAndTheNextOne() {
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 1_000)
        val ids = (1..3).map { TmdbIds.episode(20, 1, it) }
        for (id in ids) {
            files.files["/cache/${id.value}"] = 600
            library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/${id.value}"), 600, pinned = false, addedAtMs = clock++))
        }

        cache.enforce(playing = ids[0], playingHash = null, keepItems = setOfNotNull(TmdbIds.nextEpisode(ids[0])))

        assertEquals(setOf("/cache/${ids[0].value}", "/cache/${ids[1].value}"), files.files.keys)
    }

    @Test
    fun playSkipsThePackSearchesABadgeCheckJustRan() = runTest {
        engine.byQuery["Sherlock Holmes S01E02"] = listOf(hit("Sherlock Holmes S01E02 720p", "magnet:single"))
        engine.torrentsByLink["magnet:single"] = TorrentInfo("single", "x", listOf(video(0, "Sherlock.Holmes.S01E02.mkv")))
        assertNull(resolver.preResolve(episode(2)))
        engine.queries.clear()

        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(episode(2)))

        assertEquals(listOf("Sherlock Holmes S01E02"), engine.queries)
    }

    @Test
    fun aStalledPackIsMarkedForTheWholeSeason() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        resolver.resolve(episode(2))

        resolver.replace(TmdbIds.episode(20, 1, 2), "pack")

        val season = library.candidates(TmdbIds.season(20, 1)).associate { it.link to it.state }
        assertEquals(CandidateState.Stalled, season["magnet:pack"])
        // The other episodes leave the stalled pack too.
        assertEquals(PlaySource.Stream("pack2", 2), sources.playable(TmdbIds.episode(20, 1, 3)))
    }

    @Test
    fun aPackLeavesAnEpisodeChosenByHand() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
            hit("Sherlock Holmes S01E02 1080p", "magnet:single"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        engine.torrentsByLink["magnet:single"] = TorrentInfo("single", "x", listOf(video(0, "Sherlock.Holmes.S01E02.1080p.mkv")))
        resolver.resolve(episode(2))
        assertNull(resolver.choose(episode(2), "magnet:single"))

        assertTrue(resolver.replace(TmdbIds.episode(20, 1, 3), "pack"))

        assertEquals(PlaySource.Stream("single", 0), sources.playable(TmdbIds.episode(20, 1, 2)))
        assertEquals(PlaySource.Stream("pack2", 2), sources.playable(TmdbIds.episode(20, 1, 3)))
    }

    @Test
    fun theFollowerKeepsTheVideoItCachedAndEvictsAroundIt() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock.Holmes.S01.720p", "magnet:pack"))
        engine.torrentsByLink["magnet:pack"] = pack
        resolver.resolve(episode(1))
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 250)
        for (n in listOf(2, 3)) {
            val id = TmdbIds.episode(20, 1, n)
            files.files["/cache/${id.value}"] = 100
            library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/${id.value}"), 100, pinned = false, addedAtMs = clock++))
        }
        val follower = StreamFollower(engine, sources, cache, { clock })
        val state = VideoState(TmdbIds.episodeItem(20, "Sherlock Holmes", 1, 1, "The Case", 26, null, null), playing = true, positionMs = 5_000)

        follower.step(state)
        engine.progress["pack" to 0] = pack.files[0].sizeBytes
        follower.collect()
        follower.step(state)

        // Episode 1 plays on through the engine, episode 2 is next; episode 3 made room.
        assertEquals(0, engine.stopped)
        assertTrue("pack" in follower.busyHashes())
        assertTrue(sources.playable(TmdbIds.episode(20, 1, 1)) is PlaySource.Local)
        assertTrue(sources.playable(TmdbIds.episode(20, 1, 2)) is PlaySource.Local)
        assertEquals(PlaySource.Stream("pack", 2), sources.playable(TmdbIds.episode(20, 1, 3)))
    }

    @Test
    fun aTrailerPostedAsTheMovieMovesToTheNextTorrent() = runBlocking {
        engine.byQuery["Night of the Living Dead 1968"] = listOf(
            hit("Night of the Living Dead 1968 1080p", "magnet:trailer", seeders = 90),
            hit("Night of the Living Dead 1968 720p", "magnet:good"),
        )
        engine.torrentsByLink["magnet:trailer"] = TorrentInfo("trailer", "Night of the Living Dead 1968 1080p", listOf(video(0, "NOTLD.mkv", 600)))
        engine.torrentsByLink["magnet:good"] = TorrentInfo("good", "Night of the Living Dead 1968 720p", listOf(video(0, "NOTLD.mkv", 900)))
        assertEquals(VideoAvailability.ReadyToStream, resolver.resolve(movie))
        val item = TmdbIds.movieItem(catalog.movie(10))
        assertEquals(PlaySource.Stream("trailer", 0), sources.playable(item.id))
        val video = FakeVideo(VideoState(item, playing = true))
        val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { clock }), { clock }, resolver)
        val scope = CoroutineScope(Job())
        try {
            follower.follow(UnavailablePlayer(), scope, video)
            withTimeout<Unit>(5_000) { while (engine.played.isEmpty()) delay(50) }
            // The player reads 2:51 where the catalog gives 96 minutes.
            video.state.value = VideoState(item, playing = true, positionMs = 4_000, durationMs = 171_000)
            withTimeout<Unit>(5_000) { while (video.plays.isEmpty()) delay(50) }
            // The new torrent's file hasn't loaded yet: the old length must not judge it.
            delay(2_500)
        } finally {
            scope.cancel()
        }

        assertEquals(PlaySource.Stream("good", 0), sources.playable(item.id))
        assertEquals(CandidateState.Stalled, resolver.versions(movie).single { it.link == "magnet:trailer" }.state)
        assertEquals(1, video.plays.size)
    }

    @Test
    fun onlyAVideoFarShorterThanItsRuntimeIsTooShort() {
        assertTrue(isTooShort(171_000, 151 * 60_000L))
        assertFalse(isTooShort(80 * 60_000L, 151 * 60_000L), "a cut or a fast frame rate still plays")
        assertFalse(isTooShort(null, 151 * 60_000L))
        assertFalse(isTooShort(171_000, null))
        assertFalse(isTooShort(4 * 60_000L, 12 * 60_000L), "a short film's runtime is too small to judge by")
    }

    @Test
    fun aStalledVideoMovesTorrentAndReopensWhereItWas() = runBlocking {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        resolver.resolve(episode(2))
        val item = TmdbIds.episodeItem(20, "Sherlock Holmes", 1, 2, "Ghost", 26, null, null)
        val video = FakeVideo(VideoState(item, positionMs = 60_000, buffering = true))
        val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { clock }), { clock }, resolver)
        val scope = CoroutineScope(Job())
        try {
            follower.follow(UnavailablePlayer(), scope, video)
            withTimeout<Unit>(5_000) { while (engine.played.isEmpty()) delay(50) }
            // Time passes faster than the follower's ticks, so its next check sees a long wait.
            withTimeout<Unit>(5_000) {
                while (video.plays.isEmpty()) {
                    clock += 21_000
                    delay(200)
                }
            }
        } finally {
            scope.cancel()
        }

        assertEquals(listOf(item.id to 60_000L), video.plays.map { it.first.id to it.second })
        assertEquals(PlaySource.Stream("pack2", 1), sources.playable(item.id))
    }

    @Test
    fun aPackChosenByHandMovesEveryEpisodeItHolds() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        resolver.resolve(episode(2))

        assertNull(resolver.choose(episode(3), "magnet:pack2"))

        for (n in 1..3) assertEquals(PlaySource.Stream("pack2", n - 1), sources.playable(TmdbIds.episode(20, 1, n)))
    }

    @Test
    fun aStalledMovieDoesntReopenTheSameTorrentByAnotherLink() = runTest {
        engine.byQuery["Night of the Living Dead 1968"] = listOf(
            hit("Night of the Living Dead 1968 1080p", "magnet:a1", seeders = 90),
            hit("Night of the Living Dead 1968 1080p", "https://torrents/a.torrent", seeders = 50),
            hit("Night of the Living Dead 1968 720p", "magnet:b"),
        )
        val a = TorrentInfo("a", "Night of the Living Dead 1968", listOf(video(0, "Night of the Living Dead.mkv")))
        engine.torrentsByLink["magnet:a1"] = a
        engine.torrentsByLink["https://torrents/a.torrent"] = a
        engine.torrentsByLink["magnet:b"] = a.copy(infoHash = "b")
        resolver.resolve(movie)

        assertTrue(resolver.replace(TmdbIds.movie(10), "a"))

        assertEquals(PlaySource.Stream("b", 0), sources.playable(TmdbIds.movie(10)))
    }

    @Test
    fun aFileOverTheCacheLimitKeepsStreaming() {
        val logged = mutableListOf<String>()
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 1_000, log = { logged += it })
        files.files["/engine/big.mkv"] = 6_000
        files.files["/engine/ep.mkv"] = 800

        assertFalse(cache.admit(TmdbIds.movie(10), "/engine/big.mkv"))
        assertTrue(cache.admit(TmdbIds.episode(20, 1, 1), "/engine/ep.mkv"))

        assertTrue(sources.playable(TmdbIds.movie(10)) == null)
        assertTrue(sources.playable(TmdbIds.episode(20, 1, 1)) is PlaySource.Local)
        assertEquals(2, logged.size)
        assertTrue(logged[0].startsWith("Not caching tmdb:movie:10"))
    }

    @Test
    fun theFollowerSaysWhatTheEngineDoesWithACompleteFile() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(hit("Sherlock.Holmes.S01.720p", "magnet:pack"))
        engine.torrentsByLink["magnet:pack"] = pack
        resolver.resolve(episode(1))
        val logged = mutableListOf<String>()
        val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { clock }), { clock }, log = { logged += it })
        follower.step(VideoState(TmdbIds.episodeItem(20, "Sherlock Holmes", 1, 1, "The Case", 26, null, null), playing = true))
        engine.progress["pack" to 0] = pack.files[0].sizeBytes
        engine.saving = "saving"

        follower.collect()
        follower.collect()
        clock += 30_000
        engine.saving = null
        follower.collect()

        val id = TmdbIds.episode(20, 1, 1)
        assertEquals(
            listOf("Downloading $id: 100% of 476 MB", "Downloaded $id; engine save: saving after 0 s", "Engine saved $id after 30 s"),
            logged,
        )
        assertTrue(sources.playable(id) is PlaySource.Local)
    }

    private var playingNow: MediaId? = null
    private val cache = MediaCache(library, engine, files, { clock })
    private val evicting = StreamingVideoResolver(
        library, engine, sources, { catalog }, { clock }, allowed, opening = EmptyCoroutineContext,
        evict = { cache.forget(it, playingNow) },
    )

    private fun cached(id: MediaId): String {
        val path = "/cache/${id.value}"
        files.files[path] = 100
        library.addSource(id, StoredSource(MediaSource.CachedFile(path), 100, pinned = false, addedAtMs = clock))
        return path
    }

    @Test
    fun anotherVersionReplacesTheCachedFileOfTheOldOne() = runTest {
        engine.byQuery["Night of the Living Dead 1968"] = listOf(
            hit("Night of the Living Dead 1968 1080p", "magnet:a", seeders = 90),
            hit("Night of the Living Dead 1968 720p", "magnet:b"),
        )
        engine.torrentsByLink["magnet:a"] = TorrentInfo("a", "x", listOf(video(0, "Night of the Living Dead.mkv")))
        engine.torrentsByLink["magnet:b"] = TorrentInfo("b", "y", listOf(video(0, "Night of the Living Dead.mkv")))
        evicting.resolve(movie)
        val old = cached(TmdbIds.movie(10))
        assertEquals(VideoAvailability.Downloaded, evicting.known(movie))
        // Retry search landing on the same torrent keeps the cached copy.
        evicting.retry(movie)
        assertEquals(VideoAvailability.Downloaded, evicting.known(movie))

        assertNull(evicting.choose(movie, "magnet:b"))

        assertEquals(VideoAvailability.ReadyToStream, evicting.known(movie))
        assertEquals(PlaySource.Stream("b", 0), sources.playable(TmdbIds.movie(10)))
        assertFalse(files.exists(old))
    }

    @Test
    fun aPackChosenByHandDropsEachMovedEpisodesCacheButNotThePlayingFileYet() = runTest {
        engine.byQuery["Sherlock Holmes S01"] = listOf(
            hit("Sherlock.Holmes.S01.720p", "magnet:pack", seeders = 90),
            hit("Sherlock Holmes Season 1 720p", "magnet:pack2"),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        engine.torrentsByLink["magnet:pack2"] = pack.copy(infoHash = "pack2")
        evicting.resolve(episode(2))
        val first = cached(TmdbIds.episode(20, 1, 1))
        val third = cached(TmdbIds.episode(20, 1, 3))
        playingNow = TmdbIds.episode(20, 1, 3)

        assertNull(evicting.choose(episode(3), "magnet:pack2"))

        for (n in 1..3) assertEquals(VideoAvailability.ReadyToStream, evicting.known(episode(n)))
        assertFalse(files.exists(first))
        // Still being read by the player; gone once something else plays.
        assertTrue(files.exists(third))
        cache.enforce(playing = TmdbIds.episode(20, 1, 1), playingHash = null)
        assertFalse(files.exists(third))
    }

    @Test
    fun tmdbIdsRoundTrip() {
        assertEquals(VideoTarget(20, null, 1, 2), TmdbIds.targetOf(TmdbIds.episode(20, 1, 2)))
        assertEquals(VideoTarget(10, null), TmdbIds.targetOf(TmdbIds.movie(10)))
        assertEquals(TmdbIds.episode(20, 1, 3), TmdbIds.nextEpisode(TmdbIds.episode(20, 1, 2)))
        assertNull(TmdbIds.targetOf(TmdbIds.season(20, 1)))
        assertNull(TmdbIds.nextEpisode(TmdbIds.movie(10)))
    }
}

private class FakeVideo(initial: VideoState) : VideoPlayback {
    override val state = MutableStateFlow(initial)
    val plays = CopyOnWriteArrayList<Pair<ca.taibo.mediaplayer.model.Playable, Long>>()

    override fun play(item: ca.taibo.mediaplayer.model.Playable, startMs: Long) {
        plays += item to startMs
    }

    override fun playPause() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun selectAudio(id: String) = Unit

    override fun selectSubtitle(id: String?) = Unit

    override suspend fun showSubtitle(path: String) = false

    override fun close() = Unit
}
