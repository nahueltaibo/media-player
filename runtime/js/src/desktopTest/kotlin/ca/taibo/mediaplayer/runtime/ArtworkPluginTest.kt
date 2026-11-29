package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.plugin.ArtworkRequest
import ca.taibo.mediaplayer.plugin.ArtworkType
import ca.taibo.mediaplayer.plugin.HttpRequest
import ca.taibo.mediaplayer.plugin.HttpResponse
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.changesTo
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtworkPluginTest {
    private val manifest = PluginManifest(
        id = "art",
        name = "Art",
        version = "1",
        apiVersion = PLUGIN_API_VERSION,
        provides = setOf(PluginKind.Artwork),
        hosts = listOf("img.example.com"),
    )

    private fun plugin(body: String) = JsPlugin(manifest, "export default { async artwork(r) { $body } };", FakeServices())

    @Test
    fun returnsTheImageUrl() = runBlocking {
        val p = plugin("""return { url: "https://img.example.com/" + r.type + "/" + encodeURIComponent(r.album) };""")
        val image = p.artwork(ArtworkRequest(ArtworkType.Album, artist = "Band", album = "First"))
        assertEquals("https://img.example.com/album/First", image?.url)
        p.close()
    }

    @Test
    fun nullMeansNoArtwork() = runBlocking {
        val p = plugin("return null;")
        assertNull(p.artwork(ArtworkRequest(ArtworkType.Artist, artist = "Band")))
        p.close()
    }

    @Test
    fun refusesImagesFromUndeclaredHosts() = runBlocking {
        val p = plugin("""return { url: "https://tracker.example.net/pixel.gif" };""")
        val e = assertFailsWith<PluginException> { p.artwork(ArtworkRequest(ArtworkType.Album, album = "x")) }
        assertContains(e.message.orEmpty(), "didn't declare")
        p.close()
    }

    @Test
    fun anArtworkUpdateNeedsApproval() {
        val older = manifest.copy(provides = setOf(PluginKind.Metadata))
        assertTrue(older.changesTo(manifest).needsApproval)
    }

    private fun bundled(): JsPlugin = bundled(FakeServices(respond = ::musicBrainz))

    private fun bundled(services: FakeServices): JsPlugin {
        val dir = File("../../plugins/cover-art")
        val m = PluginJson.decodeFromString(PluginManifest.serializer(), File(dir, "manifest.json").readText())
        return JsPlugin(m, File(dir, m.entry).readText(), services)
    }

    private val requests = mutableListOf<HttpRequest>()

    private fun musicBrainz(r: HttpRequest): HttpResponse {
        requests += r
        val body = when {
            "/release-group/?" in r.url -> """{"release-groups":[{"id":"rg-1","score":100}]}"""
            "/artist/?" in r.url -> """{"artists":[{"id":"ar-1","score":98}]}"""
            "/artist/ar-1?" in r.url -> """{"relations":[{"type":"wikidata","url":{"resource":"https://www.wikidata.org/wiki/Q42"}}]}"""
            "EntityData/Q42.json" in r.url -> """{"entities":{"Q42":{"claims":{"P18":[{"mainsnak":{"datavalue":{"value":"Band live.jpg"}}}]}}}}"""
            "/recording/rec-1?" in r.url -> """{"releases":[{"release-group":{"id":"rg-9"}}]}"""
            else -> return HttpResponse(404, emptyMap(), "")
        }
        return HttpResponse(200, emptyMap(), body)
    }

    @Test
    fun coverArtFindsAnAlbumCover() = runBlocking {
        val p = bundled()
        val image = p.artwork(ArtworkRequest(ArtworkType.Album, artist = "Band", album = "First \"Album\""))
        assertEquals("https://coverartarchive.org/release-group/rg-1/front-250", image?.url)
        val search = requests.single()
        assertContains(search.url, "musicbrainz.org/ws/2/release-group/")
        assertTrue(search.headers["User-Agent"].orEmpty().isNotBlank(), "MusicBrainz needs a User-Agent")
        p.close()
    }

    @Test
    fun coverArtUsesTheRecordingIdForSongs() = runBlocking {
        val p = bundled()
        val image = p.artwork(ArtworkRequest(ArtworkType.Song, artist = "Band", title = "One", mbid = "rec-1"))
        assertEquals("https://coverartarchive.org/release-group/rg-9/front-250", image?.url)
        p.close()
    }

    @Test
    fun coverArtFindsAnArtistPhotoThroughWikidata() = runBlocking {
        val p = bundled()
        val image = p.artwork(ArtworkRequest(ArtworkType.Artist, artist = "Band"))
        assertEquals("https://commons.wikimedia.org/wiki/Special:FilePath/Band%20live.jpg?width=300", image?.url)
        p.close()
    }

    @Test
    fun coverArtFailsOnRateLimitsInsteadOfReportingNoArt() = runBlocking {
        val p = bundled(FakeServices(respond = { HttpResponse(503, emptyMap(), "") }))
        assertFailsWith<PluginException> { p.artwork(ArtworkRequest(ArtworkType.Album, artist = "Band", album = "First")) }
        p.close()
    }
}
