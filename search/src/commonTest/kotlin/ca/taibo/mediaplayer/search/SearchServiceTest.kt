package ca.taibo.mediaplayer.search

import ca.taibo.mediaplayer.model.AlbumPage
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.ArtistPage
import ca.taibo.mediaplayer.model.CatalogResults
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.CatalogProvider
import ca.taibo.mediaplayer.plugin.MetadataProvider
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.StreamProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private fun manifest(id: String, vararg kinds: PluginKind) =
    PluginManifest(id, id, "1", PLUGIN_API_VERSION, kinds.toSet())

private class FakeCatalog(id: String, private val results: CatalogResults, private val fail: Boolean = false) : CatalogProvider {
    override val manifest = manifest(id, PluginKind.Catalog)
    override suspend fun search(query: SearchQuery): CatalogResults = if (fail) error("down") else results
    override suspend fun artist(id: String): ArtistPage = error("unused")
    override suspend fun album(id: String): AlbumPage = error("unused")
}

private class FakeStreams(id: String, private val source: Source) : StreamProvider {
    override val manifest = manifest(id, PluginKind.Stream)
    override suspend fun streams(song: Song) = listOf(StreamCandidate(source, pluginId = manifest.id))
}

class SearchServiceTest {

    private fun service(
        catalogs: List<CatalogProvider> = emptyList(),
        streams: List<StreamProvider> = emptyList(),
    ) = SearchService(object : ProviderSource {
        override val catalogs = catalogs
        override val streams = streams
        override val metadata = emptyList<MetadataProvider>()
    }, localPluginId = "local")

    @Test
    fun mergesTheSameSongAcrossPluginsLocalFirst() = runTest {
        val remote = FakeCatalog("remote", CatalogResults(songs = listOf(Song("r1", "remote", "Blue Train", "John Coltrane", durationMs = 643_000))))
        val local = FakeCatalog("local", CatalogResults(songs = listOf(Song("/music/blue.flac", "local", "Blue Train (Remastered)", "John Coltrane", durationMs = 642_000))))
        val outcome = service(listOf(remote, local)).search(SearchQuery("blue"))
        val song = outcome.songs.single()
        assertEquals("local", song.primary.pluginId)
        assertEquals(2, song.variants.size)
    }

    @Test
    fun aFailingPluginDoesntHideOthers() = runTest {
        val ok = FakeCatalog("ok", CatalogResults(artists = listOf(Artist("a", "ok", "Coltrane"))))
        val broken = FakeCatalog("broken", CatalogResults(), fail = true)
        val outcome = service(listOf(ok, broken)).search(SearchQuery("coltrane"))
        assertIs<TopResult.ArtistResult>(outcome.top)
        assertEquals(setOf("broken"), outcome.failures.keys)
    }

    @Test
    fun candidatesPreferLocalThenHttpThenTorrent() = runTest {
        val torrent = FakeStreams("torrent", Source.Transported("torrent", JsonObject(emptyMap())))
        val http = FakeStreams("http", Source.Url("https://x/a.mp3"))
        val song = MergedSong(listOf(Song("/music/a.mp3", "local", "A", "B")))
        val kinds = service(streams = listOf(torrent, http)).candidates(song).map { it.source.kind }
        assertEquals(listOf("file", "url", "torrent"), kinds)
    }
}
