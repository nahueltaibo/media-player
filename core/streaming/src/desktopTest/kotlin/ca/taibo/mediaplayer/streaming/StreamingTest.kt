package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.CandidateState
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbumDetail
import ca.taibo.mediaplayer.engine.CatalogTrack
import ca.taibo.mediaplayer.engine.NetworkHealth
import ca.taibo.mediaplayer.engine.NetworkRules
import ca.taibo.mediaplayer.engine.PrivacyMode
import ca.taibo.mediaplayer.engine.UploadPolicy
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.SubtitleStream
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentStats
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal class FakeStreaming : Streaming {
    val torrentsByLink = mutableMapOf<String, TorrentInfo>()
    val added = mutableMapOf<String, TorrentInfo>()
    val progress = mutableMapOf<Pair<String, Int>, Long>()
    var hits = listOf<TorrentHit>()
    var store = 0L
    val played = mutableListOf<Pair<String, Int>>()
    var stopped = 0
    /** Download speed per torrent; unset ones are fast. */
    val speed = mutableMapOf<String, Long>()

    /** Live peers per torrent; unset ones have 3 while data comes. */
    val peers = mutableMapOf<String, Int>()

    override fun open(link: String, timeoutSecs: Int): TorrentInfo =
        (torrentsByLink[link] ?: throw StreamException("no peers", timedOut = true)).also { added[it.infoHash] = it }

    override fun added(infoHash: String) = added[infoHash]

    override fun streamUrl(infoHash: String, file: Int) = "http://127.0.0.1:1/s/$infoHash/$file"

    override fun play(infoHash: String, file: Int) {
        played += infoHash to file
    }

    override fun reportPosition(positionMs: Long, durationMs: Long?) = Unit

    override fun stopPlayback() {
        stopped++
    }

    override fun stats(infoHash: String): TorrentStats {
        val info = added.getValue(infoHash)
        val bytes = info.files.map { progress[infoHash to it.index] ?: 0 }
        val bps = speed[infoHash] ?: 1_000_000
        return TorrentStats("live", bps, 0, peers[infoHash] ?: if (bps > 0) 3 else 0, 3, bytes, List(64) { 0 }, null)
    }

    /** While set, files aren't saved yet and this says why. */
    var saving: String? = null

    override fun savedFile(infoHash: String, file: Int) = if (saving == null) "/engine/$infoHash/$file.flac" else null

    override fun saveState(infoHash: String, file: Int) = saving

    val downloads = mutableListOf<Pair<String, Int>>()

    override fun download(infoHash: String, file: Int) {
        downloads += infoHash to file
    }

    val prefetches = mutableListOf<Pair<String, Int>>()

    override fun prefetch(infoHash: String, file: Int) {
        prefetches += infoHash to file
    }

    val stoppedPrefetches = mutableListOf<Pair<String, Int>>()

    override fun stopPrefetch(infoHash: String, file: Int) {
        stoppedPrefetches += infoHash to file
    }

    override fun remove(infoHash: String) {
        added.remove(infoHash)
    }

    override fun torrents() = added.keys.toList()

    override fun storeBytes() = store

    var appliedRules = NetworkRules()
    var privacy: PrivacyMode = PrivacyMode.Direct

    override fun setPrivacy(mode: PrivacyMode): NetworkHealth {
        privacy = mode
        return networkHealth()
    }

    /** Null makes the health check fail. */
    var health: NetworkHealth? = NetworkHealth("direct", "direct", null, null, trafficAllowed = true, killSwitchEngaged = false)

    override fun networkHealth() = health ?: throw StreamException("engine stopped")

    override fun setRules(rules: NetworkRules) {
        appliedRules = rules
    }

    var searchFails = false
    var searches = 0

    /** Runs during each search, as other parts of the app do work meanwhile. */
    var onSearch: () -> Unit = {}

    /** Answers by query where set; [hits] answers the rest. */
    val byQuery = mutableMapOf<String, List<TorrentHit>>()
    val queries = mutableListOf<String>()

    override fun search(query: String, music: Boolean): List<TorrentHit> {
        searches++
        queries += query
        onSearch()
        if (searchFails) throw StreamException("search down")
        return byQuery[query] ?: hits
    }

    /** Subtitle files per torrent and video file. */
    val subtitleFiles = mutableMapOf<Pair<String, Int>, List<TorrentSubtitle>>()

    /** Subtitle files that never finish downloading. */
    val stalledSubtitles = mutableSetOf<Int>()

    /** Subtitle downloads asked for, and requests cancelled. */
    val subtitleCalls = mutableListOf<Int>()
    val cancelledRequests = mutableListOf<Long>()

    override fun subtitles(infoHash: String, file: Int) =
        if (infoHash in added) subtitleFiles[infoHash to file].orEmpty() else throw StreamException("not added", notFound = true)

    /** While set, subtitle downloads block until their request is cancelled, as a stuck engine read does. */
    var blockSubtitles: java.util.concurrent.CountDownLatch? = null
    val subtitleStarted = java.util.concurrent.CountDownLatch(1)

    override fun cancelSubtitles(request: Long) {
        synchronized(cancelledRequests) { cancelledRequests += request }
        blockSubtitles?.countDown()
    }

    override fun subtitleUrl(infoHash: String, file: Int, timeoutSecs: Int, request: Long): SubtitleStream {
        synchronized(subtitleCalls) { subtitleCalls += file }
        blockSubtitles?.let {
            subtitleStarted.countDown()
            it.await()
            throw StreamException("cancelled")
        }
        if (file in stalledSubtitles) throw StreamException("didn't download in time", timedOut = true)
        val path = subtitleFiles.values.flatten().first { it.index == file }.path
        return SubtitleStream("http://127.0.0.1:1/s/$infoHash/$file", vtt = path.endsWith(".vtt"))
    }

    /** Runs before each file match, to make the engine fail mid-resolve. */
    var matchHook: () -> Unit = {}

    override fun matchTrackFiles(title: String, torrentTitle: String, files: List<TorrentFileInfo>): List<Int> {
        matchHook()
        val wanted = title.lowercase()
        return files.filter { it.path.lowercase().contains(wanted) }.map { it.index }
    }
}

/** One for the album, one for the artist. */
private const val SEARCHES_PER_RESOLVE = 2

internal class FakeFiles : CacheFiles {
    val files = mutableMapOf<String, Long>()

    override fun exists(path: String) = path in files

    override fun size(path: String) = files[path] ?: 0

    override fun moveIn(from: String, name: String): String {
        val to = "/cache/$name"
        files[to] = files.remove(from) ?: 100
        return to
    }

    override fun delete(path: String) {
        files.remove(path)
    }
}

class StreamingTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val files = FakeFiles()
    private var clock = 1_000L
    private val sources = SourceResolver(library, engine, files) { clock }
    // The fake engine isn't thread-safe, so torrents open one at a time here.
    private val resolver = AlbumResolver(library, engine, sources, { clock }, opening = EmptyCoroutineContext)

    private val detail = CatalogAlbumDetail(
        id = "g1", title = "Moonlight Serenade", artistId = "a1", artistName = "Glenn Miller", year = 1994,
        coverUrl = "https://covers/g1",
        tracks = listOf(
            CatalogTrack("r1", "Moonlight Serenade", 1, 1, 200_000, "Glenn Miller"),
            CatalogTrack("r2", "In the Mood", 1, 2, 180_000, "Glenn Miller"),
            CatalogTrack("r3", "Pennsylvania 6-5000", 1, 3, 190_000, "Glenn Miller"),
        ),
    )

    private val torrent = TorrentInfo(
        "hash1", "Glenn Miller - Moonlight Serenade (1994)",
        listOf(
            TorrentFileInfo(0, "cover.jpg", 10, audio = false, video = false),
            TorrentFileInfo(1, "01 - Moonlight Serenade.flac", 100, audio = true, video = false),
            TorrentFileInfo(2, "02 - In The Mood.flac", 100, audio = true, video = false),
            TorrentFileInfo(3, "03 Pennsylvania Six-Five Thousand.flac", 100, audio = true, video = false),
        ),
    )

    private fun hit(title: String, link: String, seeders: Int? = 5) = TorrentHit(title, link, null, null, seeders, false, 0)

    @Test
    fun subtitlesAreNeverWhatPlays() {
        val id = MediaId("local:movie:1")
        library.setSubtitles(id, listOf("/videos/clip.en.srt"), clock)
        assertEquals(null, sources.playable(id))
        library.addSource(id, StoredSource(MediaSource.UserFile("/videos/clip.mkv"), 1, pinned = false, addedAtMs = 1))
        assertEquals(PlaySource.Local("/videos/clip.mkv"), sources.playable(id))
    }

    @Test
    fun resolverMatchesTracksByTitleThenNumberAndRemembersTheTorrent() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:good"] = torrent
        engine.hits = listOf(
            hit("Glenn Miller - Moonlight Serenade", "magnet:dead"),
            hit("Unrelated Album", "magnet:other"),
            hit("Glenn Miller - Moonlight Serenade (1994) FLAC", "magnet:good"),
        )

        val result = assertIs<AlbumAvailability.Known>(resolver.resolve(album, tracks))

        assertTrue(result.tracks.values.all { it == TrackAvailability.ReadyToStream })
        assertEquals(PlaySource.Stream("hash1", 3), sources.playable(tracks[2].id))
        assertEquals("magnet:good", library.torrent("hash1")?.link)
        // A second resolve uses what was found, without searching.
        engine.hits = emptyList()
        assertIs<AlbumAvailability.Known>(resolver.resolve(album, tracks))
        assertEquals(PlaySource.Stream("hash1", 1), sources.playable(tracks[0].id))
    }

    @Test
    fun webSeedsAlternateWithTheMostSeeded() {
        val album = library.saveCatalogAlbum(detail, clock).first
        fun archive(link: String) = TorrentHit("Glenn Miller Orchestra - Moonlight Serenade", link, null, null, null, true, 0)
        val hits = listOf(
            hit("Glenn Miller Moonlight Serenade", "few", seeders = 2),
            archive("archive1"),
            archive("archive2"),
            archive("archive3"),
            hit("Glenn Miller Moonlight Serenade", "many", seeders = 40),
        )
        assertEquals(listOf("archive1", "many", "archive2", "few", "archive3"), resolver.candidates(hits, album).map { it.link })
    }

    @Test
    fun resolverPrefersTheTorrentThatDeliversOverTheBetterSeededDeadOne() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:dead"] = torrent.copy(infoHash = "dead")
        engine.torrentsByLink["magnet:live"] = torrent.copy(infoHash = "live")
        engine.speed["dead"] = 0
        engine.hits = listOf(
            hit("Glenn Miller - Moonlight Serenade", "magnet:dead", seeders = 90),
            hit("Glenn Miller - Moonlight Serenade", "magnet:live", seeders = 3),
        )

        resolver.resolve(album, tracks)

        assertEquals(PlaySource.Stream("live", 1), sources.playable(tracks[0].id))
        val states = library.candidates(album.id).associate { it.link to it.state }
        assertEquals(mapOf("magnet:dead" to CandidateState.Fits, "magnet:live" to CandidateState.Chosen), states)
        assertFalse("dead" in engine.added)
    }

    @Test
    fun aStalledStreamMovesToTheNextCandidate() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:a"] = torrent.copy(infoHash = "a")
        engine.torrentsByLink["magnet:b"] = torrent.copy(infoHash = "b")
        engine.hits = listOf(
            hit("Glenn Miller - Moonlight Serenade", "magnet:a", seeders = 50),
            hit("Glenn Miller - Moonlight Serenade", "magnet:b", seeders = 5),
        )
        resolver.resolve(album, tracks)
        assertEquals(PlaySource.Stream("a", 2), sources.playable(tracks[1].id))
        val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { clock }), { clock }, resolver)
        val waiting = PlayerState(queue = listOf(QueueEntry(1, tracks[1])), index = 0, buffering = true)

        engine.speed["a"] = 0
        follower.step(waiting)
        assertEquals(null, follower.stalled(waiting))
        clock += 25_000
        val stall = follower.stalled(waiting)
        assertEquals(tracks[1].id to "a", stall)
        assertTrue(resolver.replace(stall!!.first, stall.second))

        assertEquals(PlaySource.Stream("b", 2), sources.playable(tracks[1].id))
        assertEquals(CandidateState.Stalled, library.candidates(album.id).first { it.link == "magnet:a" }.state)
        follower.step(waiting.copy(buffering = false))
        assertEquals("b" to 2, engine.played.last())
        // Each torrent is reported once per track.
        follower.step(waiting)
        assertEquals(null, follower.stalled(waiting))
        clock += 25_000
        assertEquals(tracks[1].id to "b", follower.stalled(waiting))
        assertEquals(null, follower.stalled(waiting))
        clock += 25_000
        assertEquals(null, follower.stalled(waiting))
    }

    @Test
    fun choosingAnotherVersionReplacesTheTracksSources() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:a"] = torrent.copy(infoHash = "a")
        engine.torrentsByLink["magnet:b"] = torrent.copy(infoHash = "b", files = torrent.files.take(2))
        engine.hits = listOf(
            hit("Glenn Miller - Moonlight Serenade", "magnet:a", seeders = 50),
            hit("Glenn Miller - Moonlight Serenade", "magnet:b", seeders = 5),
        )
        resolver.resolve(album, tracks)

        // The user's pick needs only one matching track.
        assertEquals(null, resolver.choose(album, tracks, "magnet:b"))

        assertEquals(PlaySource.Stream("b", 1), sources.playable(tracks[0].id))
        assertEquals(null, sources.playable(tracks[1].id))
        val states = resolver.versions(album).associate { it.link to it.state }
        assertEquals(mapOf("magnet:a" to CandidateState.Fits, "magnet:b" to CandidateState.Chosen), states)
    }

    @Test
    fun retrySearchesANotFoundAlbumAtOnce() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        resolver.resolve(album, tracks)
        assertFalse(library.finding(album.id)!!.found)

        engine.torrentsByLink["magnet:good"] = torrent
        engine.hits = listOf(hit("Glenn Miller Moonlight Serenade", "magnet:good"))
        clock += 60 * 60_000
        resolver.resolve(album, tracks)
        assertEquals(SEARCHES_PER_RESOLVE, engine.searches)

        val result = assertIs<AlbumAvailability.Known>(resolver.retry(album, tracks))
        assertTrue(result.tracks.values.all { it == TrackAvailability.ReadyToStream })
    }

    @Test
    fun aFailedSearchIsRetriedSoonerThanAMiss() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.searchFails = true
        resolver.resolve(album, tracks)
        assertTrue(library.finding(album.id)!!.searchFailed)

        clock += 5 * 60_000
        resolver.resolve(album, tracks)
        assertEquals(SEARCHES_PER_RESOLVE, engine.searches)
        clock += 6 * 60_000
        engine.searchFails = false
        resolver.resolve(album, tracks)
        assertEquals(2 * SEARCHES_PER_RESOLVE, engine.searches)
        // A search that worked but found nothing waits a day.
        assertFalse(library.finding(album.id)!!.searchFailed)
        clock += 60 * 60_000
        resolver.resolve(album, tracks)
        assertEquals(2 * SEARCHES_PER_RESOLVE, engine.searches)
    }

    private val discography = TorrentInfo(
        "disco", "Glenn Miller - Discography",
        listOf(
            TorrentFileInfo(0, "Live/Moonlight Serenade (En Vivo)/01 Moonlight Serenade.mp3", 100, audio = true, video = false),
            TorrentFileInfo(1, "Live/Moonlight Serenade (En Vivo)/02 In the Mood.mp3", 100, audio = true, video = false),
            TorrentFileInfo(2, "Albums/1994. Moonlight Serenade/01. Moonlight Serenade.mp3", 100, audio = true, video = false),
            TorrentFileInfo(3, "Albums/1994. Moonlight Serenade/02. In the Mood.mp3", 100, audio = true, video = false),
            TorrentFileInfo(4, "Albums/1994. Moonlight Serenade/03. Pennsylvania 6-5000.mp3", 100, audio = true, video = false),
            TorrentFileInfo(5, "Albums/1996. Pennsylvania 6-5000/01. Pennsylvania 6-5000.mp3", 100, audio = true, video = false),
            TorrentFileInfo(6, "Albums/1996. Pennsylvania 6-5000/02. Tuxedo Junction.mp3", 100, audio = true, video = false),
        ),
    )

    @Test
    fun aDiscographyFillsAnAlbumWithNoTorrentOfItsOwnAndIsRememberedForTheArtist() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:rar"] = torrent.copy(infoHash = "rar", files = listOf(TorrentFileInfo(0, "Moonlight Serenade.rar", 100, audio = false, video = false)))
        engine.torrentsByLink["magnet:disco"] = discography
        engine.hits = listOf(
            hit("Glenn Miller - Moonlight Serenade [rar]", "magnet:rar"),
            hit("Glenn Miller - Discography", "magnet:disco", seeders = 0),
        )

        resolver.resolve(album, tracks)

        // The studio album's folder, not the live one listed first.
        assertEquals(listOf(2, 3, 4), tracks.map { (sources.playable(it.id) as PlaySource.Stream).file })

        val other = detail.copy(
            id = "g2", title = "Pennsylvania 6-5000",
            tracks = listOf(CatalogTrack("r5", "Pennsylvania 6-5000", 1, 1, null, "Glenn Miller"), CatalogTrack("r6", "Tuxedo Junction", 1, 2, null, "Glenn Miller")),
        )
        val (album2, tracks2) = library.saveCatalogAlbum(other, clock)
        engine.hits = emptyList()
        resolver.resolve(album2, tracks2)
        assertEquals(listOf(5, 6), tracks2.map { (sources.playable(it.id) as PlaySource.Stream).file })
    }

    @Test
    fun discographiesSpanningTheAlbumsYearOpenFirstAndUnseededAlbumsStillCount() {
        val album = library.saveCatalogAlbum(detail, clock).first
        val hits = listOf(
            hit("Glenn Miller Moonlight Serenade", "unseeded", seeders = 0),
            hit("Glenn Miller - Complete Collection", "disco", seeders = 4),
            hit("Glenn Miller Moonlight Serenade", "seeded", seeders = 2),
            hit("Glenn Gould - Complete Collection", "other artist", seeders = 9),
            hit("Glenn Miller - Discografia", "old disco", seeders = 0),
            hit("Glenn Miller - Collection 1939-1999", "disco to 1999", seeders = 0),
            hit("Glenn Miller - Discography 1935-1942", "too early", seeders = 30),
            hit("Glenn Miller feat Someone - In the Mood (complete)", "single", seeders = 20),
        )
        // The album is from 1994: a collection spanning it opens first, and one ending in 1942
        // can't hold it.
        assertEquals(
            listOf("seeded", "disco to 1999", "disco", "old disco", "unseeded"),
            resolver.candidates(hits, album).map { it.link },
        )
    }

    @Test
    fun anAlbumWithNoFittingTorrentIsNotFound() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.hits = listOf(hit("Glenn Miller - Moonlight Serenade", "magnet:none", seeders = 0))

        val result = assertIs<AlbumAvailability.Known>(resolver.resolve(album, tracks))

        assertTrue(result.tracks.values.all { it == TrackAvailability.NotFound })
        assertFalse(library.finding(album.id)!!.found)
    }

    @Test
    fun followerStreamsThePlayingTrackAndCachesItWhenComplete() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:good"] = torrent
        engine.hits = listOf(hit("Glenn Miller Moonlight Serenade", "magnet:good"))
        resolver.resolve(album, tracks)
        // The resolver's speed probe downloads too.
        engine.downloads.clear()
        val cache = MediaCache(library, engine, files, { clock })
        val follower = StreamFollower(engine, sources, cache, { clock })
        val state = PlayerState(queue = listOf(QueueEntry(1, tracks[0])), index = 0, playing = true)

        follower.step(state)
        assertEquals(listOf("hash1" to 1), engine.played)
        assertEquals(listOf("hash1" to 1), engine.downloads)

        engine.progress["hash1" to 1] = 100
        files.files["/engine/hash1/1.flac"] = 100
        follower.collect()

        val local = assertIs<PlaySource.Local>(sources.playable(tracks[0].id))
        assertTrue(local.path.startsWith("/cache/"))
        assertEquals(TrackAvailability.Downloaded, (resolver.availability(album, tracks) as AlbumAvailability.Known).tracks[tracks[0].id])
        follower.step(PlayerState())
        assertEquals(1, engine.stopped)
    }

    @Test
    fun followerDownloadsTheNextTwoStreamedTracksAndCachesThem() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:good"] = torrent
        engine.hits = listOf(hit("Glenn Miller Moonlight Serenade", "magnet:good"))
        resolver.resolve(album, tracks)
        // The resolver's speed probe downloads too.
        engine.downloads.clear()
        val cache = MediaCache(library, engine, files, { clock })
        val follower = StreamFollower(engine, sources, cache, { clock })
        val queue = tracks.mapIndexed { i, t -> QueueEntry(i.toLong(), t) }
        val state = PlayerState(queue = queue, index = 0, playing = true)

        follower.step(state)
        follower.ahead(state)
        assertEquals(listOf("hash1" to 1, "hash1" to 2, "hash1" to 3), engine.downloads)
        // Asked once: the next round finds them pending.
        follower.ahead(state)
        assertEquals(3, engine.downloads.size)

        engine.progress["hash1" to 2] = 100
        files.files["/engine/hash1/2.flac"] = 100
        follower.collect()
        assertIs<PlaySource.Local>(sources.playable(tracks[1].id))
        assertIs<PlaySource.Stream>(sources.playable(tracks[2].id))
    }

    @Test
    fun aKeptAlbumDownloadsEveryTrackAndStaysUntilUnkept() = runTest {
        val (album, tracks) = library.saveCatalogAlbum(detail, clock)
        engine.torrentsByLink["magnet:good"] = torrent
        engine.hits = listOf(hit("Glenn Miller Moonlight Serenade", "magnet:good"))
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 150)
        val follower = StreamFollower(engine, sources, cache, { clock })
        val keeper = OfflineKeeper(library, resolver, follower, sources) { clock }
        val key = OfflineKey.album(album.id)

        keeper.setKept(key, true)
        // Never resolved: the keeper finds the torrent first.
        keeper.sync()
        assertTrue(engine.downloads.containsAll(listOf("hash1" to 1, "hash1" to 2, "hash1" to 3)))
        assertEquals(OfflineProgress(0, 3), keeper.progress(tracks))

        (1..3).forEach {
            engine.progress["hash1" to it] = 100
            files.files["/engine/hash1/$it.flac"] = 100
        }
        follower.collect()

        // 300 bytes against a 150 limit, all kept.
        assertTrue(keeper.progress(tracks).complete)
        keeper.setKept(key, false)
        cache.enforce(playing = null, playingHash = null)
        assertEquals(1, tracks.count { sources.playable(it.id) is PlaySource.Local })
    }

    @Test
    fun cacheEvictsLeastRecentlyPlayedFirstAndNeverThePlayingItem() {
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 250)
        val ids = (1..4).map { MediaId("mb:track:x:$it") }
        ids.forEachIndexed { i, id ->
            files.files["/cache/$i"] = 100
            library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/$i"), 100, pinned = i == 0, addedAtMs = 0))
        }
        library.recordPlay(ids[1], 50)
        library.recordPlay(ids[2], 10)
        library.recordPlay(ids[3], 5)

        cache.enforce(playing = ids[3], playingHash = null)

        // 400 bytes against a 250 limit: the two others go, oldest first; pinned and playing stay.
        assertEquals(setOf("/cache/0", "/cache/3"), files.files.keys)
        assertEquals(200, cache.usedBytes())
    }

    @Test
    fun whatThePlayersPlayIsNeverEvictedThoughNoCallerNamesIt() {
        val ids = (1..3).map { MediaId("pod:ep:$it") }
        val cache = MediaCache(library, engine, files, { clock }, limitBytes = 150, playing = { setOf(ids[0], ids[1]) })
        ids.forEachIndexed { i, id ->
            files.files["/cache/$i"] = 100
            library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/$i"), 100, pinned = false, addedAtMs = 0))
        }

        cache.enforce(playing = null, playingHash = null)
        assertEquals(setOf("/cache/0", "/cache/1"), files.files.keys)
        cache.clear(playing = null, playingHash = null)
        assertEquals(setOf("/cache/0", "/cache/1"), files.files.keys)
    }

    @Test
    fun clearingTheCacheKeepsPinnedAndPlayingFilesAndThePlayingTorrent() {
        val cache = MediaCache(library, engine, files, { clock })
        val ids = (1..3).map { MediaId("mb:track:x:$it") }
        ids.forEachIndexed { i, id ->
            files.files["/cache/$i"] = 100
            library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/$i"), 100, pinned = i == 0, addedAtMs = 0))
        }
        engine.added["playing"] = torrent.copy(infoHash = "playing")
        engine.added["idle"] = torrent.copy(infoHash = "idle")

        cache.clear(playing = ids[2], playingHash = "playing")

        assertEquals(setOf("/cache/0", "/cache/2"), files.files.keys)
        assertEquals(listOf("playing"), engine.torrents())
    }

    @Test
    fun aNewLimitIsSavedAndEnforcedAtOnce() {
        val gb = 1L shl 30
        files.files["/cache/big"] = 2 * gb
        library.addSource(MediaId("mb:track:x:1"), StoredSource(MediaSource.CachedFile("/cache/big"), 2 * gb, false, 0))
        val cache = MediaCache(library, engine, files, { clock })
        assertEquals(MediaCache.DEFAULT_LIMIT_BYTES, cache.limitBytes)

        cache.setLimit(gb, playing = null, playingHash = null)

        assertTrue(files.files.isEmpty())
        assertEquals(gb, MediaCache(library, engine, files, { clock }).limitBytes)
    }

    @Test
    fun wifiOnlyPausesDownloadsOnMobileDataAndSettingsPersist() = runTest {
        val unmetered = MutableStateFlow(false)
        val rules = StreamRules(library, engine, unmetered, detectsMobileData = true)
        assertEquals(RuleSettings(), rules.settings.value)
        assertFalse(rules.waitingForWifi.first())

        val chosen = RuleSettings(wifiOnly = true, upload = UploadPolicy.WhilePlaying, downloadLimitBps = 1024, uploadLimitBps = null)
        rules.update(chosen)

        assertTrue(rules.waitingForWifi.first())
        assertEquals(NetworkRules(true, UploadPolicy.WhilePlaying, 1024, null), rules.rules(chosen, unmetered = false))
        assertFalse(rules.rules(chosen, unmetered = true).downloadsPaused)
        assertEquals(chosen, StreamRules(library, engine, unmetered, true).settings.value)
        val job = launch(Dispatchers.Default) { rules.follow(this) }
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (!engine.appliedRules.downloadsPaused) delay(10) }
        }
        unmetered.value = true
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (engine.appliedRules.downloadsPaused) delay(10) }
        }
        job.cancel()
    }

    private class MemorySecrets(override val available: Boolean = true) : SecretStore {
        val values = mutableMapOf<String, String>()
        var broken = false

        override fun read(name: String): String? {
            check(!broken) { "the key is gone" }
            return values[name]
        }

        override fun write(name: String, value: String?) {
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    @Test
    fun privacySecretsStayOutOfPreferencesAndAnUnreadableOneHoldsTraffic() {
        val secrets = MemorySecrets()
        val privacy = PrivacySettings(library, secrets)
        assertEquals(PrivacyMode.Direct, privacy.mode())

        privacy.save(PrivacyMode.Socks5("proxy.example", 1080, "me", "hunter2"))

        assertEquals(PrivacyMode.Socks5("proxy.example", 1080, "me", "hunter2"), privacy.mode())
        assertEquals("hunter2", secrets.values["socks_password"])
        val prefs = listOf("privacy.mode", "privacy.socks_host", "privacy.socks_port", "privacy.socks_username", "privacy.socks_has_password")
        assertFalse(prefs.any { library.setting(it)?.contains("hunter2") == true })
        // Saving again without a password keeps the saved one.
        privacy.save(PrivacyMode.Socks5("proxy.example", 1081, "me", null))
        assertEquals("hunter2", (privacy.mode() as PrivacyMode.Socks5).password)

        privacy.save(PrivacyMode.WireGuard("[Interface] PrivateKey = secret"))
        secrets.broken = true
        assertIs<PrivacyMode.Hold>(privacy.mode())
    }

    @Test
    fun protectedModesNeedAKeyStore() {
        val privacy = PrivacySettings(library, MemorySecrets(available = false))
        assertTrue(runCatching { privacy.save(PrivacyMode.WireGuard("x")) }.isFailure)
        assertEquals(PrivacyMode.Direct, privacy.mode())
    }

    @Test
    fun missingCachedFileFallsBackToTheTorrent() {
        val id = MediaId("mb:track:x:1")
        library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/gone"), 1, false, 0))
        library.addSource(id, StoredSource(MediaSource.TorrentFile("hash1", 2), 1, false, 0))

        assertEquals(PlaySource.Stream("hash1", 2), sources.playable(id))
        assertTrue(library.sources(id).none { it.source is MediaSource.CachedFile })
    }

    @Test
    fun catalogIdsKeepMusicBrainzBareAndNamespaceTheRest() {
        assertEquals(MediaId("mb:album:g1"), CatalogIds.album("g1"))
        assertEquals(MediaId("mb:track:g1:r1"), CatalogIds.track("g1", "r1"))
        assertEquals(MediaId("dz:album:7"), CatalogIds.album("dz:7"))
        assertEquals(MediaId("dz:track:7:70"), CatalogIds.track("dz:7", "dz:70"))
        assertEquals("dz:4938", CatalogIds.catalogId(CatalogIds.artist("dz:4938")))
        assertEquals("g1", CatalogIds.catalogId(CatalogIds.artist("g1")))
        assertTrue(CatalogIds.isCatalog(MediaId("it:album:3")))
        assertFalse(CatalogIds.isCatalog(MediaId("local:1")))
        assertEquals(null, CatalogIds.catalogId(MediaId("local:1")))
    }
}
