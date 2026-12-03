package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A stand-in for a player's data source or a downloader: it opens addresses, and refuses some. */
private class FakeDataSource(private val failing: Map<String, IOException>) {
    constructor(failing: Set<String>) : this(failing.associateWith { ConnectException("Connection refused") })

    val opened = mutableListOf<String>()

    fun open(url: String): String {
        opened += url
        failing[url]?.let { throw it }
        return "bytes of $url"
    }
}

class RemoteSourceTest {
    private val episode = MediaId("pod:ep:1")

    @Test
    fun anHttpEnclosureIsFetchedOverHttps() {
        val source = PlaySource.Remote("http://cdn.example.com/ep1.mp3?x=1")
        assertEquals("https://cdn.example.com/ep1.mp3?x=1", source.uri())
        assertTrue(source.upgraded)
        val data = FakeDataSource(emptySet())
        assertEquals("bytes of https://cdn.example.com/ep1.mp3?x=1", openRemote(source) { data.open(it) })
        assertEquals(listOf("https://cdn.example.com/ep1.mp3?x=1"), data.opened)
        assertFalse(PlaySource.Remote("https://cdn.example.com/ep1.mp3").upgraded)
    }

    @Test
    fun aFailingHttpsUpgradeNeedsAnInsecureConnection() {
        val source = PlaySource.Remote("HTTP://old.example.com/ep1.mp3")
        val data = FakeDataSource(setOf("https://old.example.com/ep1.mp3"))
        val error = assertFailsWith<InsecureConnectionException> { openRemote(source) { data.open(it) } }
        assertEquals("This episode needs an insecure connection", error.message)
        assertTrue(needsInsecureConnection(RuntimeException("source error", error)))
    }

    @Test
    fun aFailedHandshakeNeedsAnInsecureConnection() {
        val source = PlaySource.Remote("http://old.example.com/ep1.mp3")
        val data = FakeDataSource(mapOf(source.uri() to IOException("source error", SSLHandshakeException("no cert"))))
        assertFailsWith<InsecureConnectionException> { openRemote(source) { data.open(it) } }
    }

    @Test
    fun beingOfflineOrA404KeepsItsOwnError() {
        val source = PlaySource.Remote("http://old.example.com/ep1.mp3")
        val offline = FakeDataSource(mapOf(source.uri() to UnknownHostException("old.example.com")))
        assertIs<UnknownHostException>(assertFailsWith<IOException> { openRemote(source) { offline.open(it) } })
        val missing = FakeDataSource(mapOf(source.uri() to IOException("Response code: 404")))
        assertFalse(assertFailsWith<IOException> { openRemote(source) { missing.open(it) } } is InsecureConnectionException)
        val slow = FakeDataSource(mapOf(source.uri() to SocketTimeoutException("read timed out")))
        assertFalse(assertFailsWith<IOException> { openRemote(source) { slow.open(it) } } is InsecureConnectionException)
        assertFalse(isInsecureFailure(IOException("wrapped", UnknownHostException("x"))))
        val unreachable = FakeDataSource(
            mapOf(source.uri() to ConnectException("failed to connect to old.example.com/1.2.3.4 (port 443): connect failed: ENETUNREACH (Network is unreachable)")),
        )
        assertFalse(assertFailsWith<IOException> { openRemote(source) { unreachable.open(it) } } is InsecureConnectionException)
        assertFalse(isInsecureFailure(ConnectException("Network is unreachable")))
        assertTrue(isInsecureFailure(ConnectException("Connection refused")))
    }

    @Test
    fun aFailingHttpsEnclosureIsAnOrdinaryError() {
        val source = PlaySource.Remote("https://gone.example.com/ep1.mp3")
        val data = FakeDataSource(setOf("https://gone.example.com/ep1.mp3"))
        val error = assertFailsWith<IOException> { openRemote(source) { data.open(it) } }
        assertFalse(error is InsecureConnectionException)
        assertFalse(needsInsecureConnection(error))
    }

    @Test
    fun aDownloadedEpisodePlaysFromDiskBeforeItsEnclosure() {
        val library = openMediaLibrary(null)
        val files = FakeFiles()
        val sources = SourceResolver(library, null, files) { 1 }
        library.addSource(episode, StoredSource(MediaSource.Remote("http://cdn.example.com/ep1.mp3"), null, false, 1))
        assertEquals(PlaySource.Remote("http://cdn.example.com/ep1.mp3"), sources.playable(episode))
        assertEquals("https://cdn.example.com/ep1.mp3", sources.uri(episode))
        files.files["/cache/ep1.mp3"] = 100
        library.addSource(episode, StoredSource(MediaSource.CachedFile("/cache/ep1.mp3"), 100, true, 2))
        assertIs<PlaySource.Local>(sources.playable(episode))
    }
}
