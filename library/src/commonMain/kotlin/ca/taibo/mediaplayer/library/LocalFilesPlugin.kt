package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.AlbumPage
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.ArtistPage
import ca.taibo.mediaplayer.model.CatalogResults
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.CatalogProvider
import ca.taibo.mediaplayer.plugin.PLUGIN_API_VERSION
import ca.taibo.mediaplayer.plugin.PluginKind
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.StreamProvider

/** The built-in source for files in picked folders and app downloads. */
class LocalFilesPlugin(private val library: Library) : CatalogProvider, StreamProvider {

    override val manifest = PluginManifest(
        id = LOCAL_PLUGIN_ID,
        name = "Local files",
        version = "1",
        apiVersion = PLUGIN_API_VERSION,
        provides = setOf(PluginKind.Catalog, PluginKind.Stream),
        description = "Music in your picked folders and your downloads",
    )

    override suspend fun search(query: SearchQuery): CatalogResults {
        val songs = library.search(query)
        return CatalogResults(
            songs = songs,
            artists = songs.mapNotNull { it.artist }.distinct().map { Artist(it, LOCAL_PLUGIN_ID, it) },
            albums = songs.filter { it.album != null }.distinctBy { it.albumId }.map {
                Album(it.albumId!!, LOCAL_PLUGIN_ID, it.album!!, it.artist)
            },
        )
    }

    override suspend fun artist(id: String): ArtistPage {
        val songs = library.byArtist(id)
        return ArtistPage(
            artist = Artist(id, LOCAL_PLUGIN_ID, id),
            topSongs = songs,
            albums = songs.filter { it.album != null }.distinctBy { it.albumId }.map { Album(it.albumId!!, LOCAL_PLUGIN_ID, it.album!!, it.artist) },
        )
    }

    override suspend fun album(id: String): AlbumPage {
        val (title, artist) = id.split('\u0000', limit = 2).let { it[0] to it.getOrNull(1) }
        val songs = library.byAlbum(title, artist)
        return AlbumPage(Album(id, LOCAL_PLUGIN_ID, title, artist?.ifEmpty { null }), songs)
    }

    override suspend fun streams(song: Song): List<StreamCandidate> =
        if (song.pluginId == LOCAL_PLUGIN_ID) listOf(StreamCandidate(Source.File(song.id), pluginId = LOCAL_PLUGIN_ID)) else emptyList()
}
