package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbumDetail
import ca.taibo.mediaplayer.engine.CatalogTrack
import ca.taibo.mediaplayer.engine.StreamException
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentStats
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.QueueEntry
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class FakeStreaming : Streaming {
    val torrentsByLink = mutableMapOf<String, TorrentInfo>()
    val added = mutableMapOf<String, TorrentInfo>()
    val progress = mutableMapOf<Pair<String, Int>, Long>()
    var hits = listOf<TorrentHit>()
    var store = 0L
    val played = mutableListOf<Pair<String, Int>>()
    var stopped = 0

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
        return TorrentStats("live", 0, 0, 1, 1, bytes, List(64) { 0 }, null)
    }

    override fun savedFile(infoHash: String, file: Int) = "/engine/$infoHash/$file.flac"

    val downloads = mutableListOf<Pair<String, Int>>()

    override fun download(infoHash: String, file: Int) {
        downloads += infoHash to file
    }

    override fun remove(infoHash: String) {
        added.remove(infoHash)
    }

    override fun torrents() = added.keys.toList()

    override fun storeBytes() = store

    override fun search(query: String, music: Boolean) = hits

    override fun matchTrackFiles(title: String, torrentTitle: String, files: List<TorrentFileInfo>): List<Int> {
        val wanted = title.lowercase()
        return files.filter { it.path.lowercase().contains(wanted) }.map { it.index }
    }
}

private class FakeFiles : CacheFiles {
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
    private val resolver = AlbumResolver(library, engine, sources) { clock }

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
        assertEquals(Playable.Stream("hash1", 3), sources.playable(tracks[2].id))
        assertEquals("magnet:good", library.torrent("hash1")?.link)
        // A second resolve uses what was found, without searching.
        engine.hits = emptyList()
        assertIs<AlbumAvailability.Known>(resolver.resolve(album, tracks))
        assertEquals(Playable.Stream("hash1", 1), sources.playable(tracks[0].id))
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
        assertEquals(listOf("archive1", "many", "archive2", "few"), resolver.candidates(hits, album).map { it.link })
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
        val cache = MediaCache(library, engine, files, { clock })
        val follower = StreamFollower(engine, sources, cache) { clock }
        val state = PlayerState(queue = listOf(QueueEntry(1, tracks[0])), index = 0, playing = true)

        follower.step(state)
        assertEquals(listOf("hash1" to 1), engine.played)
        assertEquals(listOf("hash1" to 1), engine.downloads)

        engine.progress["hash1" to 1] = 100
        files.files["/engine/hash1/1.flac"] = 100
        follower.collect()

        val local = assertIs<Playable.Local>(sources.playable(tracks[0].id))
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
        val cache = MediaCache(library, engine, files, { clock })
        val follower = StreamFollower(engine, sources, cache) { clock }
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
        assertIs<Playable.Local>(sources.playable(tracks[1].id))
        assertIs<Playable.Stream>(sources.playable(tracks[2].id))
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
    fun missingCachedFileFallsBackToTheTorrent() {
        val id = MediaId("mb:track:x:1")
        library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/gone"), 1, false, 0))
        library.addSource(id, StoredSource(MediaSource.TorrentFile("hash1", 2), 1, false, 0))

        assertEquals(Playable.Stream("hash1", 2), sources.playable(id))
        assertTrue(library.sources(id).none { it.source is MediaSource.CachedFile })
    }
}
