package ca.taibo.mediaplayer.plugin

import ca.taibo.mediaplayer.model.AlbumPage
import ca.taibo.mediaplayer.model.ArtistPage
import ca.taibo.mediaplayer.model.CatalogResults
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.model.Source
import ca.taibo.mediaplayer.model.StreamCandidate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A loaded plugin. Cast to the provider interfaces its manifest declares. */
interface Plugin {
    val manifest: PluginManifest
    suspend fun close() {}
}

interface CatalogProvider : Plugin {
    suspend fun search(query: SearchQuery): CatalogResults
    suspend fun artist(id: String): ArtistPage
    suspend fun album(id: String): AlbumPage
}

interface StreamProvider : Plugin {
    suspend fun streams(song: Song): List<StreamCandidate>
}

interface MetadataProvider : Plugin {
    /** Returns the song with any fields it could fill in. */
    suspend fun enrich(song: Song): Song
}

interface ArtworkProvider : Plugin {
    /** An image for the album, artist or song, or null when the plugin has none. */
    suspend fun artwork(request: ArtworkRequest): ArtworkImage?
}

@Serializable
enum class ArtworkType {
    @SerialName("album") Album,
    @SerialName("artist") Artist,
    @SerialName("song") Song,
}

/** What to find a picture of. [mbid] is the MusicBrainz id of the song, album or artist, when known. */
@Serializable
data class ArtworkRequest(
    val type: ArtworkType,
    val artist: String? = null,
    val album: String? = null,
    val title: String? = null,
    val mbid: String? = null,
)

@Serializable
data class ArtworkImage(val url: String)

interface TransportProvider : Plugin {
    suspend fun open(source: Source.Transported): TransportSession
}

/**
 * A source being fetched into a file. The player reads [path] directly,
 * asking [available] before each read so it never reads past what has arrived.
 */
interface TransportSession {
    /** Absolute path of the file being filled. */
    val path: String
    val sizeBytes: Long

    /**
     * Contiguous bytes ready from [offset]. Telling the plugin where playback
     * reads lets it fetch that part first. Returns 0 when nothing is ready yet.
     */
    suspend fun available(offset: Long): Long

    /** What the plugin can tell about the transfer. Plugins without `status()` report nothing. */
    suspend fun status(): TransportStatus = TransportStatus()

    suspend fun close()
}

@Serializable
data class TransportStatus(
    val peers: Int? = null,
    /** Bytes of the file fetched so far, in any order. */
    @SerialName("downloaded") val downloadedBytes: Long? = null,
    /** Where the player last read, and the contiguous bytes ready from there. */
    @SerialName("readPos") val readPosition: Long? = null,
    @SerialName("ready") val readyBytes: Long? = null,
    /** Whether pieces are being shared with peers right now. */
    val sharing: Boolean? = null,
)

val Plugin.id get() = manifest.id
