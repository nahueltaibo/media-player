package ca.taibo.mediaplayer.engine

/** One file of a torrent. */
data class TorrentFileInfo(val index: Int, val path: String, val sizeBytes: Long, val audio: Boolean, val video: Boolean)

data class TorrentInfo(val infoHash: String, val name: String, val files: List<TorrentFileInfo>)

/** What a torrent is doing. [pieces] holds 64 percentages, one per equal run of the torrent. */
data class TorrentStats(
    val state: String,
    val downloadBps: Long,
    val uploadBps: Long,
    val peersLive: Int,
    val peersSeen: Int,
    val fileBytes: List<Long>,
    val pieces: List<Int>,
    val error: String?,
)

data class TorrentHit(
    val title: String,
    val link: String,
    val infoHash: String?,
    val sizeBytes: Long?,
    val seeders: Int?,
    val webSeed: Boolean,
    val score: Int,
)

/** When the app serves torrent pieces to other peers. */
enum class UploadPolicy { Off, WhilePlaying, Always }

/** How the engine may use the network. Limits are bytes per second; null is unlimited. */
data class NetworkRules(
    val downloadsPaused: Boolean = false,
    val upload: UploadPolicy = UploadPolicy.Always,
    val downloadLimitBps: Long? = null,
    val uploadLimitBps: Long? = null,
)

/** A streaming call failed; [message] is safe to show. [timedOut] means nothing answered in time. */
class StreamException(message: String, val timedOut: Boolean = false, val notFound: Boolean = false) : Exception(message)

/**
 * Torrent streaming. Every call blocks, so call it from a background dispatcher. See the Rust
 * `Streamer` for what each one does.
 */
interface Streaming {
    fun open(link: String, timeoutSecs: Int): TorrentInfo

    fun added(infoHash: String): TorrentInfo?

    /** A loopback URL holding a secret token: don't log it. */
    fun streamUrl(infoHash: String, file: Int): String

    fun play(infoHash: String, file: Int)

    fun reportPosition(positionMs: Long, durationMs: Long?)

    fun stopPlayback()

    fun stats(infoHash: String): TorrentStats

    /** Where the complete file was saved, once it has been. The app may move it. */
    fun savedFile(infoHash: String, file: Int): String?

    fun download(infoHash: String, file: Int)

    fun remove(infoHash: String)

    fun torrents(): List<String>

    fun storeBytes(): Long

    /** Takes effect at once, for every torrent. */
    fun setRules(rules: NetworkRules)

    fun search(query: String, music: Boolean): List<TorrentHit>

    /** Files whose names match [title], best first, as indexes. */
    fun matchTrackFiles(title: String, torrentTitle: String, files: List<TorrentFileInfo>): List<Int>
}

data class CatalogArtist(val id: String, val name: String, val disambiguation: String?, val country: String?)

data class CatalogAlbum(val id: String, val title: String, val year: Int?, val kind: String, val coverUrl: String)

data class CatalogTrack(val id: String, val title: String, val disc: Int, val number: Int, val durationMs: Long?, val artist: String)

data class CatalogAlbumDetail(
    val id: String,
    val title: String,
    val artistId: String?,
    val artistName: String,
    val year: Int?,
    val coverUrl: String,
    val tracks: List<CatalogTrack>,
)

class CatalogException(message: String) : Exception(message)

/** The online music catalog. Calls block and are spaced a second apart. */
interface MusicCatalog {
    fun searchArtists(query: String): List<CatalogArtist>

    fun artistAlbums(artistId: String): List<CatalogAlbum>

    fun album(albumId: String): CatalogAlbumDetail
}

/** Starts streaming with its files under [dataDir]. Fails like [loadStreamingEngine]. */
expect fun startStreaming(dataDir: String): Streaming

expect fun openMusicCatalog(): MusicCatalog
