package ca.taibo.mediaplayer.runtime

import ca.taibo.mediaplayer.model.AlbumPage
import ca.taibo.mediaplayer.model.ArtistPage
import ca.taibo.mediaplayer.model.CatalogResults
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.SourceSerializer
import ca.taibo.mediaplayer.model.StreamCandidate
import ca.taibo.mediaplayer.plugin.ArtworkImage
import ca.taibo.mediaplayer.plugin.ArtworkProvider
import ca.taibo.mediaplayer.plugin.ArtworkRequest
import ca.taibo.mediaplayer.plugin.CatalogProvider
import ca.taibo.mediaplayer.plugin.HostServices
import ca.taibo.mediaplayer.plugin.MetadataProvider
import ca.taibo.mediaplayer.plugin.PluginException
import ca.taibo.mediaplayer.plugin.PluginJson
import ca.taibo.mediaplayer.plugin.PluginManifest
import ca.taibo.mediaplayer.plugin.StreamProvider
import ca.taibo.mediaplayer.plugin.TransportProvider
import ca.taibo.mediaplayer.plugin.TransportSession
import ca.taibo.mediaplayer.plugin.TransportStatus
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A JavaScript plugin. It implements every provider interface; the registry only
 * hands it out for the kinds its manifest declares.
 */
class JsPlugin(
    override val manifest: PluginManifest,
    source: String,
    services: HostServices,
    private val callTimeout: Duration = 20.seconds,
    private val openTimeout: Duration = 90.seconds,
) : CatalogProvider, StreamProvider, MetadataProvider, TransportProvider, ArtworkProvider {

    private val instance = JsInstance(manifest, source, services)
    private val downloadDir = services.downloadDir(manifest.id)

    override suspend fun search(query: SearchQuery): CatalogResults =
        call("search", CatalogResults.serializer(), encode(SearchQuery.serializer(), query)).let { r ->
            r.copy(
                songs = r.songs.map { it.copy(pluginId = manifest.id) },
                artists = r.artists.map { it.copy(pluginId = manifest.id) },
                albums = r.albums.map { it.copy(pluginId = manifest.id) },
            )
        }

    override suspend fun artist(id: String): ArtistPage =
        call("artist", ArtistPage.serializer(), encode(String.serializer(), id)).let { p ->
            p.copy(
                artist = p.artist.copy(pluginId = manifest.id),
                topSongs = p.topSongs.map { it.copy(pluginId = manifest.id) },
                albums = p.albums.map { it.copy(pluginId = manifest.id) },
            )
        }

    override suspend fun album(id: String): AlbumPage =
        call("album", AlbumPage.serializer(), encode(String.serializer(), id)).let { p ->
            p.copy(album = p.album.copy(pluginId = manifest.id), songs = p.songs.map { it.copy(pluginId = manifest.id) })
        }

    override suspend fun streams(song: Song): List<StreamCandidate> =
        call("streams", ListSerializer(StreamCandidate.serializer()), encode(Song.serializer(), song))
            .map { it.copy(pluginId = manifest.id) }

    override suspend fun enrich(song: Song): Song =
        call("enrich", Song.serializer(), encode(Song.serializer(), song)).copy(id = song.id, pluginId = song.pluginId)

    /** The app fetches the image, so its URL must be on a declared host like any `host.fetch`. */
    override suspend fun artwork(request: ArtworkRequest): ArtworkImage? {
        val image = call("artwork", ArtworkImage.serializer().nullable, encode(ArtworkRequest.serializer(), request)) ?: return null
        if (!manifest.mayFetch(image.url)) throw PluginException("${manifest.name} returned artwork from a host it didn't declare: ${image.url}")
        return image
    }

    override suspend fun open(source: Source.Transported): TransportSession {
        val opened = call("open", OpenedSession.serializer(), encode(SourceSerializer, source), timeout = openTimeout)
        val path = confinedPath(downloadDir, opened.file)
        return object : TransportSession {
            override val path = path
            override val sizeBytes = opened.size

            override suspend fun available(offset: Long): Long =
                call("available", Long.serializer(), encode(String.serializer(), opened.session), encode(Long.serializer(), offset))

            override suspend fun status(): TransportStatus =
                runCatching { call("status", TransportStatus.serializer(), encode(String.serializer(), opened.session)) }.getOrDefault(TransportStatus())

            override suspend fun close() {
                runCatching { call("close", JsonElement.serializer(), encode(String.serializer(), opened.session)) }
            }
        }
    }

    override suspend fun close() = instance.stop()

    private suspend fun <T> call(
        method: String,
        result: KSerializer<T>,
        vararg args: JsonElement,
        timeout: Duration = callTimeout,
    ): T {
        val reply = instance.call(method, buildJsonArray { args.forEach { add(it) } }.toString(), timeout)
        return try {
            PluginJson.decodeFromJsonElement(result, reply)
        } catch (e: Exception) {
            throw PluginException("${manifest.name} returned an unexpected result from $method(): ${e.message}", e)
        }
    }

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement = PluginJson.encodeToJsonElement(serializer, value)

    @Serializable
    private data class OpenedSession(val session: String, val file: String, val size: Long)
}
