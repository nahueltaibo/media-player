package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The order a video's sources are tried in: a file, the user's server, a torrent. */
class ServerOrderTest {
    private val movie = TmdbIds.movie(10)
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val files = FakeFiles()
    private val server = object : ServerSource {
        var up = true
        var url: String? = "http://homelab/file"

        override fun holds(id: MediaId) = up && id == movie

        var open = false

        override fun keeps(id: MediaId) = open && id == movie

        override suspend fun answers(id: MediaId) = holds(id)

        override fun open(id: MediaId) = url.takeIf { holds(id) }

        override fun original(id: MediaId) = if (holds(id)) ServerFile("http://homelab/original", "a.mkv", 5) else null
    }
    private val sources = SourceResolver(library, engine, files, server) { 1L }

    private fun torrent() {
        engine.added["hash"] = TorrentInfo("hash", "A Movie", emptyList())
        library.addSource(movie, StoredSource(MediaSource.TorrentFile("hash", 0), null, pinned = false, addedAtMs = 1))
    }

    @Test
    fun theServerComesBeforeATorrent() = runTest {
        torrent()
        assertEquals(PlaySource.Server, sources.playable(movie))
        assertEquals("http://homelab/file", sources.uri(movie))
        assertEquals("http://homelab/original", sources.fileUri(movie))
        assertTrue(sources.serverAnswers(movie))
        assertEquals(PlaySource.Stream("hash", 0), sources.playable(movie, fromServer = false))
    }

    @Test
    fun aFileOnTheDeviceComesBeforeTheServer() = runTest {
        files.files["/cache/a.mkv"] = 5
        library.addSource(movie, StoredSource(MediaSource.CachedFile("/cache/a.mkv"), 5, pinned = false, addedAtMs = 1))
        assertEquals("/cache/a.mkv", sources.uri(movie))
        assertFalse(sources.serverAnswers(movie))
    }

    @Test
    fun aServerThatIsOffOrCantPlayItGivesWayToTheTorrent() {
        torrent()
        server.url = null
        assertEquals("http://127.0.0.1:1/s/hash/0", sources.uri(movie))
        server.up = false
        assertEquals(PlaySource.Stream("hash", 0), sources.playable(movie))
        // Except for the video it is playing, which waits for it.
        server.open = true
        assertNull(sources.uri(movie))
    }
}
