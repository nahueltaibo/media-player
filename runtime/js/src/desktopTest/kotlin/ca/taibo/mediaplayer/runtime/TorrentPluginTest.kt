package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.plugin.HttpResponse
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.validate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Runs the real torrent plugin against a web seed served by a fake HTTP layer. */
class TorrentPluginTest {
    private val dir = File("../../plugins/torrent")
    private val manifest = PluginJson.decodeFromString(PluginManifest.serializer(), File(dir, "manifest.json").readText()).also { it.validate() }
    private val source = File(dir, "plugin.js").readText()

    private val pieceLength = 32_768
    private val cover = Random(1).nextBytes(1_000)
    private val song = Random(2).nextBytes(300_000)
    private val all = cover + song

    private fun bencode(value: Any): ByteArray = when (value) {
        is Int -> "i${value}e".toByteArray()
        is String -> bencode(value.toByteArray())
        is ByteArray -> "${value.size}:".toByteArray() + value
        is List<*> -> "l".toByteArray() + value.flatMap { bencode(it!!).toList() } + "e".toByteArray()
        is Map<*, *> -> "d".toByteArray() +
            value.entries.sortedBy { it.key as String }.flatMap { (bencode(it.key!!) + bencode(it.value!!)).toList() } +
            "e".toByteArray()
        else -> error("can't encode $value")
    }

    private fun torrentFile(): ByteArray {
        val sha = MessageDigest.getInstance("SHA-1")
        val pieces = ByteArrayOutputStream()
        all.toList().chunked(pieceLength).forEach { pieces.write(sha.digest(it.toByteArray())) }
        val info = mapOf(
            "name" to "album",
            "piece length" to pieceLength,
            "pieces" to pieces.toByteArray(),
            "files" to listOf(
                mapOf("length" to cover.size, "path" to listOf("cover.jpg")),
                mapOf("length" to song.size, "path" to listOf("song.mp3")),
            ),
        )
        return bencode(mapOf("info" to info, "url-list" to "https://seed.example/"))
    }

    @Test
    fun everyPluginInTheRepoLoads() = runBlocking {
        File("../../plugins").listFiles()!!.filter { File(it, "manifest.json").isFile }.forEach { dir ->
            val m = PluginJson.decodeFromString(PluginManifest.serializer(), File(dir, "manifest.json").readText()).also { it.validate() }
            val plugin = JsPlugin(m, File(dir, m.entry).readText(), FakeServices())
            // A missing method proves the module loaded; a syntax error would say "crashed".
            val error = kotlin.runCatching { plugin.enrich(ca.taibo.mediaplayer.model.Song("x", title = "x")) }.exceptionOrNull()
            kotlin.test.assertContains(error?.message.orEmpty(), "has no enrich()", message = "${dir.name}: ${error?.message}")
            plugin.close()
        }
    }

    @Test
    fun streamsTheChosenFileFromAWebSeed() = runBlocking {
        val torrent = torrentFile()
        var rangeRequests = 0
        val services = FakeServices(respond = { r ->
            when (r.url) {
                "https://seed.example/album.torrent" -> HttpResponse(200, emptyMap(), torrent)
                "https://seed.example/album/song.mp3", "https://seed.example/album/cover.jpg" -> {
                    rangeRequests++
                    val body = if (r.url.endsWith("song.mp3")) song else cover
                    val (from, to) = r.headers.getValue("Range").removePrefix("bytes=").split("-").map(String::toInt)
                    HttpResponse(206, emptyMap(), body.copyOfRange(from, to + 1))
                }
                else -> HttpResponse(404, emptyMap(), "")
            }
        })
        val plugin = JsPlugin(manifest, source, services)
        val session = plugin.open(
            Source.Transported(
                "torrent",
                JsonObject(mapOf("torrentUrl" to JsonPrimitive("https://seed.example/album.torrent"), "fileName" to JsonPrimitive("song.mp3"))),
            ),
        )
        assertEquals(song.size.toLong(), session.sizeBytes)
        withTimeout(30_000) {
            while (session.available(0) < song.size) delay(50)
        }
        assertContentEquals(song, services.fileData.getValue(session.path))
        assertEquals(1000L, session.available(song.size - 1000L))
        val status = session.status()
        assertEquals(song.size.toLong(), status.downloadedBytes)
        // A finished download stops, so it no longer shares.
        assertEquals(false, status.sharing)
        assert(rangeRequests > 0)
        session.close()
        plugin.close()
    }
}
