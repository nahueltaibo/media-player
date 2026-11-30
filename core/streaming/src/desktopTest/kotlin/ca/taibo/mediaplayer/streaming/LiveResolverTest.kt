package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.openMusicCatalog
import ca.taibo.mediaplayer.engine.startStreaming
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/** Resolves real albums against the live catalog and swarm. Runs only with LIVE=true. */
class LiveResolverTest {
    @Test
    fun resolvesAPublicDomainAlbum() {
        if (System.getenv("LIVE") != "true") return
        val dir = Files.createTempDirectory("live").toFile()
        val library = openMediaLibrary(null)
        val engine = startStreaming(dir.resolve("engine").absolutePath)
        val catalog = openMusicCatalog()
        val sources = SourceResolver(library, engine, FileCache(dir.resolve("cache")), System::currentTimeMillis)
        val resolver = AlbumResolver(library, engine, sources, System::currentTimeMillis)
        val artist = catalog.searchArtists(System.getenv("LIVE_ARTIST") ?: "Glenn Miller").first()
        val pattern = System.getenv("LIVE_ALBUM") ?: "Serenade"
        val albums = catalog.artistAlbums(artist.id).filter { it.title.contains(pattern, ignoreCase = true) }.take(4)
        var found = false
        val first = albums.firstOrNull()?.let { library.saveCatalogAlbum(catalog.album(it.id), 0).first }
        if (first != null) {
            val hits = runCatching { engine.search("${first.artistName} ${first.title}", music = true) }
            println("search: ${hits.exceptionOrNull()?.message ?: "${hits.getOrThrow().size} hits"}")
            for (hit in resolver.candidates(hits.getOrElse { emptyList() }, first)) {
                val opened = runCatching { engine.open(hit.link, 45) }
                println("  ${hit.title} webSeed=${hit.webSeed} seeders=${hit.seeders}: " +
                    (opened.exceptionOrNull()?.message ?: "${opened.getOrThrow().files.count { it.audio }} audio files"))
            }
        }
        for (a in albums) {
            val (album, tracks) = library.saveCatalogAlbum(catalog.album(a.id), 0)
            val result = runBlocking { resolver.resolve(album, tracks) } as AlbumAvailability.Known
            val ready = result.tracks.values.count { it == TrackAvailability.ReadyToStream }
            println("${album.title}: $ready of ${tracks.size} ready, torrent ${library.finding(album.id)?.infoHash}")
            if (ready > 0) found = true
        }
        assertTrue(found, "no album resolved")
    }
}
