package ca.taibo.mediaplayer.cast

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LanMediaServerTest {
    private val server = LanMediaServer()
    private val bytes = ByteArray(10_000) { (it % 251).toByte() }
    private val file = File.createTempFile("cast", ".mp3").apply {
        deleteOnExit()
        writeBytes(bytes)
    }

    @AfterTest
    fun stop() = server.stop()

    private fun start(): String {
        server.start(InetAddress.getLoopbackAddress())
        return server.publish(SeekableMedia.file(file, mimeOf(file.name)), "mp3")
    }

    private fun get(url: String, range: String? = null, method: String = "GET"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            range?.let { setRequestProperty("Range", it) }
        }

    @Test
    fun servesTheWholeFile() {
        val c = get(start())
        assertEquals(200, c.responseCode)
        assertEquals("audio/mpeg", c.contentType)
        assertEquals("bytes", c.getHeaderField("Accept-Ranges"))
        assertTrue(bytes.contentEquals(c.inputStream.readBytes()))
    }

    @Test
    fun servesARange() {
        val c = get(start(), "bytes=100-199")
        assertEquals(206, c.responseCode)
        assertEquals("bytes 100-199/10000", c.getHeaderField("Content-Range"))
        assertTrue(bytes.copyOfRange(100, 200).contentEquals(c.inputStream.readBytes()))
    }

    @Test
    fun servesTheTailAndAnOpenEndedRange() {
        val url = start()
        assertTrue(bytes.copyOfRange(9_990, 10_000).contentEquals(get(url, "bytes=-10").inputStream.readBytes()))
        val open = get(url, "bytes=9000-")
        assertEquals("bytes 9000-9999/10000", open.getHeaderField("Content-Range"))
        assertEquals(1_000, open.inputStream.readBytes().size)
    }

    @Test
    fun refusesARangePastTheEnd() {
        val c = get(start(), "bytes=20000-")
        assertEquals(416, c.responseCode)
        assertEquals("bytes */10000", c.getHeaderField("Content-Range"))
    }

    @Test
    fun answersHeadWithoutABody() {
        val c = get(start(), method = "HEAD")
        assertEquals(200, c.responseCode)
        assertEquals("10000", c.getHeaderField("Content-Length"))
    }

    @Test
    fun aWrongTokenFindsNothing() {
        val url = start()
        val token = url.split('/')[3]
        val forged = url.replace(token, token.reversed())
        assertEquals(404, get(forged).responseCode)
        assertEquals(404, get(url.substringBeforeLast('/') + "/99.mp3").responseCode)
        assertEquals(405, get(url, method = "POST").responseCode)
    }

    @Test
    fun theTokenIsLongAndNewEachStart() {
        val first = start()
        val token = first.split('/')[3]
        assertTrue(token.length >= 43, "32 random bytes")
        val second = start()
        assertNotEquals(token, second.split('/')[3])
        val origin = second.split('/').take(3).joinToString("/")
        val oldPath = first.split('/').drop(3).joinToString("/")
        assertEquals(404, get("$origin/$oldPath").responseCode)
    }

    @Test
    fun stoppingClosesThePort() {
        val url = start()
        server.stop()
        assertFalse(server.running)
        assertFailsWith<IOException> { get(url).responseCode }
        assertFailsWith<IllegalStateException> { server.publish(SeekableMedia.file(file, "audio/mpeg"), null) }
    }

    @Test
    fun onlyLanAddressesCount() {
        assertTrue(LanMediaServer.isPrivate(InetAddress.getByName("192.168.1.20")))
        assertTrue(LanMediaServer.isPrivate(InetAddress.getByName("10.0.0.5")))
        assertTrue(LanMediaServer.isPrivate(InetAddress.getByName("fd12::1")))
        assertTrue(LanMediaServer.isPrivate(InetAddress.getByName("fe80::1")))
        assertFalse(LanMediaServer.isPrivate(InetAddress.getByName("8.8.8.8")))
        assertFalse(LanMediaServer.isPrivate(InetAddress.getByName("2001:4860::1")))
        assertFailsWith<IllegalArgumentException> { LanMediaServer.localAddressFor("8.8.8.8") }
    }

    @Test
    fun allowsReceiverPagesToReadIt() {
        val url = start()
        assertEquals("*", get(url).getHeaderField("Access-Control-Allow-Origin"))
        val preflight = get(url, method = "OPTIONS")
        assertEquals(204, preflight.responseCode)
        assertEquals("*", preflight.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue("Range" in preflight.getHeaderField("Access-Control-Allow-Headers"))
    }

    @Test
    fun aRelayedRangeGetsTheFilesRealTotal() {
        server.start(InetAddress.getLoopbackAddress())
        // Stands in for the engine's loopback server, leaving the total out.
        val engine = LanMediaServer()
        try {
            engine.start(InetAddress.getLoopbackAddress())
            val partial = ServedMedia { MediaResponse(206, "application/octet-stream", 10, "bytes 0-9/*", ByteArray(10).inputStream()) }
            val relayed = server.publish(LoopbackMedia(engine.publish(partial, "mkv"), "video/x-matroska", size = 5_000), "mkv")
            val c = get(relayed, "bytes=0-9")
            assertEquals(206, c.responseCode)
            assertEquals("bytes 0-9/5000", c.getHeaderField("Content-Range"))
            assertEquals("video/x-matroska", c.contentType)
        } finally {
            engine.stop()
        }
    }
}
