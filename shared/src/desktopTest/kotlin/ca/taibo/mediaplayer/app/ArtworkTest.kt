package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.library.LOCAL_PLUGIN_ID
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.plugin.ArtworkImage
import ca.taibo.mediaplayer.plugin.ArtworkProvider
import ca.taibo.mediaplayer.plugin.ArtworkRequest
import ca.taibo.mediaplayer.plugin.HttpGateway
import ca.taibo.mediaplayer.plugin.HttpResponse
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.io.Buffer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

private val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(40) { it.toByte() }
private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()) + ByteArray(40)

class ArtworkCacheTest {
    private val dir = Files.createTempDirectory("art").toString()
    private var clock = 1_000L

    @Test
    fun survivesARestart() = runBlocking {
        ArtworkCache(dir, now = { clock }).put("album:a|b", JPEG)
        val hit = assertIs<CachedArt.Hit>(ArtworkCache(dir, now = { clock }).get("album:a|b"))
        assertContentEquals(JPEG, hit.bytes)
    }

    @Test
    fun evictsTheLeastRecentlyUsedPastTheLimit() = runBlocking {
        val cache = ArtworkCache(dir, maxBytes = 100, now = { clock })
        cache.put("one", ByteArray(40)); clock++
        cache.put("two", ByteArray(40)); clock++
        cache.get("one"); clock++
        cache.put("three", ByteArray(40))
        assertIs<CachedArt.Hit>(cache.get("one"))
        assertEquals(CachedArt.Unknown, cache.get("two"))
        assertIs<CachedArt.Hit>(cache.get("three"))
        assertEquals(80, cache.sizeBytes)
    }

    @Test
    fun remembersMissesUntilTheyExpire() = runBlocking {
        val cache = ArtworkCache(dir, missingTtlMs = 50, now = { clock })
        cache.putMissing("artist:x")
        assertEquals(CachedArt.Missing, ArtworkCache(dir, missingTtlMs = 50, now = { clock }).get("artist:x"))
        clock += 51
        assertEquals(CachedArt.Unknown, cache.get("artist:x"))
    }
}

class TagPicturesTest {
    private fun syncsafe(n: Int) = byteArrayOf((n shr 21 and 0x7f).toByte(), (n shr 14 and 0x7f).toByte(), (n shr 7 and 0x7f).toByte(), (n and 0x7f).toByte())
    private fun int(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    private fun apic(type: Int, data: ByteArray): ByteArray {
        val body = byteArrayOf(0) + "image/jpeg".encodeToByteArray() + byteArrayOf(0, type.toByte()) + "cover".encodeToByteArray() + byteArrayOf(0) + data
        return "APIC".encodeToByteArray() + int(body.size) + byteArrayOf(0, 0) + body
    }

    private fun read(bytes: ByteArray) = TagPictures.read(Buffer().apply { write(bytes) })

    @Test
    fun readsTheFrontCoverFromId3() {
        val title = "TIT2".encodeToByteArray() + int(4) + byteArrayOf(0, 0, 0) + "One".encodeToByteArray()
        val frames = title + apic(type = 0, data = PNG) + apic(type = 3, data = JPEG)
        val tag = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0) + syncsafe(frames.size) + frames
        assertContentEquals(JPEG, read(tag + ByteArray(64)))
    }

    @Test
    fun readsAFlacPicture() {
        val mime = "image/jpeg".encodeToByteArray()
        val picture = int(3) + int(mime.size) + mime + int(0) + ByteArray(16) + int(JPEG.size) + JPEG
        val streamInfo = byteArrayOf(0, 0, 0, 34) + ByteArray(34)
        val pictureBlock = byteArrayOf((0x80 or 6).toByte(), 0, (picture.size shr 8).toByte(), picture.size.toByte()) + picture
        assertContentEquals(JPEG, read("fLaC".encodeToByteArray() + streamInfo + pictureBlock))
    }

    @Test
    fun otherFilesHaveNone() {
        assertNull(read(ByteArray(64)))
    }
}

class ArtworkServiceTest {
    private val dir = Files.createTempDirectory("art").toString()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val manifest = PluginManifest("cover", "Cover", "1", PLUGIN_API_VERSION, setOf(PluginKind.Artwork), hosts = listOf("img.example.com"))
    private val catalog = PluginManifest("shop", "Shop", "1", PLUGIN_API_VERSION, setOf(PluginKind.Catalog), hosts = listOf("shop.example.com"))

    private val requests = mutableListOf<ArtworkRequest>()
    private val downloads = mutableListOf<String>()
    private var failing = false

    private val plugin = object : ArtworkProvider {
        override val manifest = this@ArtworkServiceTest.manifest
        override suspend fun artwork(request: ArtworkRequest): ArtworkImage? {
            synchronized(requests) { requests += request }
            if (failing) error("503")
            return if (request.album == "Unknown") null else ArtworkImage("https://img.example.com/${request.album}")
        }
    }

    private fun service(embedded: EmbeddedArtwork = EmbeddedArtwork { null }) = ArtworkService(
        cache = ArtworkCache(dir, now = System::currentTimeMillis),
        http = HttpGateway { r -> synchronized(downloads) { downloads += r.url }; HttpResponse(200, emptyMap(), JPEG) },
        embedded = embedded,
        providers = { listOf(plugin) },
        manifestOf = { id -> listOf(manifest, catalog).firstOrNull { it.id == id } },
        localFileOf = { _, _ -> "/music/a.mp3" },
        scope = scope,
        now = System::currentTimeMillis,
        pluginIntervalMs = 0,
    )

    private val remote = Song("1", "shop", "One", artist = "Band", album = "First")

    @Test
    fun anEmbeddedPictureWinsOverPlugins() = runBlocking {
        val local = Song("/music/a.mp3", LOCAL_PLUGIN_ID, "One", artist = "Band", album = "First")
        assertContentEquals(PNG, service(embedded = { PNG }).load(ArtworkRef.of(local)))
        assertEquals(emptyList(), requests)
    }

    @Test
    fun aLocalAlbumRowUsesOneOfItsFiles() = runBlocking {
        var asked: String? = null
        val ref = ArtworkRef(ca.taibo.mediaplayer.plugin.ArtworkType.Album, "Band", "First", pluginId = LOCAL_PLUGIN_ID)
        assertContentEquals(PNG, service(embedded = { asked = it; PNG }).load(ref))
        assertEquals("/music/a.mp3", asked)
    }

    @Test
    fun asksPluginsOnceEvenAcrossRestarts() = runBlocking {
        val songs = listOf(remote, remote.copy(id = "2", title = "Two"))
        val first = service()
        songs.map { s -> async { first.load(ArtworkRef.of(s)) } }.awaitAll()
        assertContentEquals(JPEG, service().load(ArtworkRef.album("First", "Band")))
        assertEquals(1, requests.size)
        assertEquals(listOf("https://img.example.com/First"), downloads)
    }

    @Test
    fun cachesMissesButNotFailures() = runBlocking {
        assertNull(service().load(ArtworkRef.album("Unknown", "Band")))
        assertNull(service().load(ArtworkRef.album("Unknown", "Band")))
        assertEquals(1, requests.size)

        failing = true
        assertNull(service().load(ArtworkRef.album("Second", "Band")))
        failing = false
        // A fresh service has no memory of the failure, and the disk cache never stored one.
        assertContentEquals(JPEG, service().load(ArtworkRef.album("Second", "Band")))
    }

    @Test
    fun catalogUrlsMustBeOnTheCatalogsHosts() = runBlocking {
        service().load(ArtworkRef.of(remote.copy(artworkUrl = "https://shop.example.com/1.jpg")))
        service().load(ArtworkRef.of(remote.copy(album = "Second", artworkUrl = "https://elsewhere.example.net/2.jpg")))
        assertEquals(listOf("https://shop.example.com/1.jpg", "https://img.example.com/Second"), downloads)
    }
}
