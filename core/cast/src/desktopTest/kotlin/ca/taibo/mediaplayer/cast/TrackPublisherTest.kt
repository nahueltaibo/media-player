package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.streaming.CacheFiles
import ca.taibo.mediaplayer.streaming.SourceResolver
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackPublisherTest {
    private val library = openMediaLibrary(null)
    private val dir = File(System.getProperty("java.io.tmpdir"), "cast-${System.nanoTime()}").apply { mkdirs() }
    private val movie = Movie(MediaId("local:movie:1"), "Sintel", durationMs = 888_000)
    private val video = File(dir, "Sintel.mkv").apply { writeBytes(ByteArray(4_000) { it.toByte() }) }
    private val noFiles = object : CacheFiles {
        override fun exists(path: String) = File(path).isFile
        override fun size(path: String) = File(path).length()
        override fun moveIn(from: String, name: String) = from
        override fun delete(path: String) = Unit
    }
    private val server = LanMediaServer()
    private val publisher = TrackPublisher(SourceResolver(library, null, noFiles) { 0 }, null, server = server)
    private val meta = VideoMeta("Sintel", 888_000, year = 2010)

    init {
        library.upsert(movie, 1)
        library.addSource(movie.id, StoredSource(MediaSource.UserFile(video.path), null, pinned = false, addedAtMs = 0))
        server.start(InetAddress.getLoopbackAddress())
    }

    @AfterTest
    fun stop() {
        server.stop()
        dir.deleteRecursively()
    }

    private fun fetch(url: String): HttpURLConnection = URL(url).openConnection() as HttpURLConnection

    private fun sidecar(name: String, bytes: ByteArray): SubtitleSource {
        val file = File(dir, name).apply { writeBytes(bytes) }
        return SubtitleSource(file.path, file.path, "es", "File", vtt = false)
    }

    @Test
    fun servesAVideoAsVideo() {
        val media = assertNotNull(publisher.publishVideo(movie.id, meta, emptyList()))
        assertEquals("video/x-matroska", media.mimeType)
        assertEquals(meta, media.video)
        assertTrue(media.url.endsWith(".mkv"))
        val c = fetch(media.url)
        assertEquals(200, c.responseCode)
        assertEquals(4_000, c.inputStream.readBytes().size)
        assertNull(publisher.publishVideo(MediaId("local:movie:2"), meta, emptyList()))
    }

    @Test
    fun servesAnSrtSidecarAsWebVtt() {
        // Latin-1, as older Spanish SRT files are.
        val srt = "1\r\n00:00:01,500 --> 00:00:03,000\r\n¿Qué?\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val ass = SubtitleSource("/videos/Sintel.ass", "/videos/Sintel.ass", "en", "File", vtt = false)
        val media = assertNotNull(publisher.publishVideo(movie.id, meta, listOf(sidecar("Sintel.es.srt", srt), ass)))
        val subtitle = media.subtitles.single()
        assertEquals(1L, subtitle.trackId)
        assertEquals("es", subtitle.language)
        val c = fetch(subtitle.url)
        assertEquals(200, c.responseCode)
        assertTrue(c.contentType.startsWith("text/vtt"))
        assertEquals("*", c.getHeaderField("Access-Control-Allow-Origin"))
        assertEquals("WEBVTT\n\n1\n00:00:01.500 --> 00:00:03.000\n¿Qué?\n\n\n", c.inputStream.readBytes().toString(Charsets.UTF_8))
        val asSrt = fetch(assertNotNull(subtitle.srtUrl)).inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("00:00:01,500" in asSrt && "¿Qué?" in asSrt)
    }

    @Test
    fun relaysTorrentSubtitlesWithoutTheEnginesUrl() {
        // Stands in for the engine's loopback server, whose URL holds its own token.
        val engine = LanMediaServer()
        try {
            engine.start(InetAddress.getLoopbackAddress())
            val vtt = "WEBVTT\n\n00:01.000 --> 00:02.000\nHello\n"
            val secret = engine.publish(TextMedia("text/vtt") { vtt }, "vtt")
            val torrent = SubtitleSource("torrent:Subs/English.vtt", secret, "en", "English", vtt = true, loopback = true)
            val media = assertNotNull(publisher.publishVideo(movie.id, meta, listOf(torrent)))
            val subtitle = media.subtitles.single()
            assertEquals("torrent:Subs/English.vtt", subtitle.id)
            assertFalse(secret.split('/')[3] in subtitle.url)
            assertNull(subtitle.srtUrl)
            assertFalse(secret in torrent.toString())
            assertEquals(vtt, fetch(subtitle.url).inputStream.readBytes().toString(Charsets.UTF_8))
        } finally {
            engine.stop()
        }
    }

    @Test
    fun decodesSubtitlesByMarkThenUtf8ThenLatin1() {
        assertEquals("é", decodeSubtitle(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "é".toByteArray()))
        assertEquals("é", decodeSubtitle(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "é".toByteArray(Charsets.UTF_16LE)))
        assertEquals("ñandú", decodeSubtitle("ñandú".toByteArray()))
        assertEquals("ñandú", decodeSubtitle("ñandú".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun convertsSrtTimesAndDropsCueSettings() {
        val vtt = srtToVtt("﻿1\n0:00:01,5 --> 00:00:02,250 X1:10\nHi\n")
        assertEquals("WEBVTT\n\n1\n00:00:01.500 --> 00:00:02.250\nHi\n\n", vtt)
    }

    @Test
    fun typesVideosByName() {
        assertEquals("video/webm", mimeOf("a.webm", video = true))
        assertEquals("audio/webm", mimeOf("a.webm"))
        assertEquals("video/mp4", mimeOf("a.m4v", video = true))
        assertEquals("video/x-msvideo", mimeOf("a.AVI", video = true))
        assertEquals("video/quicktime", mimeOf("a.mov", video = true))
        assertEquals("video/mp2t", mimeOf("a.m2ts", video = true))
        assertEquals("video/mp4", mimeOf("a.unknown", video = true))
        assertEquals("audio/mpeg", mimeOf(null))
    }
}
