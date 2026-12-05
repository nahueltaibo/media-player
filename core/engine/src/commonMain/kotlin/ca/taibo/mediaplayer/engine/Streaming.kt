package ca.taibo.mediaplayer.engine

/** One file of a torrent. */
data class TorrentFileInfo(val index: Int, val path: String, val sizeBytes: Long, val audio: Boolean, val video: Boolean)

data class TorrentInfo(val infoHash: String, val name: String, val files: List<TorrentFileInfo>)

/** A subtitle file of a torrent that belongs to one of its videos. [language] is a code such as `en` or `pt-BR`. */
data class TorrentSubtitle(val index: Int, val path: String, val language: String?, val forced: Boolean, val sdh: Boolean)

/** A subtitle file on the loopback server, as SRT or, when [vtt], WebVTT. [url] holds a secret token: don't log it. */
data class SubtitleStream(val url: String, val vtt: Boolean)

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

/** What a torrent search looks for: [Music] and [Books] search audio and rank for albums or audiobooks. */
enum class SearchMode { Video, Music, Books }

/** When the app serves torrent pieces to other peers. */
enum class UploadPolicy { Off, WhilePlaying, Always }

/** How the engine may use the network. Limits are bytes per second; null is unlimited. */
data class NetworkRules(
    val downloadsPaused: Boolean = false,
    val upload: UploadPolicy = UploadPolicy.Always,
    val downloadLimitBps: Long? = null,
    val uploadLimitBps: Long? = null,
)

/**
 * How the engine's traffic leaves the device. Outside [Direct] the kill switch applies: nothing
 * connects until the mode is verified, nor while it is down.
 */
sealed interface PrivacyMode {
    data object Direct : PrivacyMode

    /** [username] and [password] go together or not at all. */
    data class Socks5(val host: String, val port: Int, val username: String?, val password: String?) : PrivacyMode {
        override fun toString() = "Socks5($host:$port)"
    }

    /** [config] is a `wg-quick` file, private key included. */
    data class WireGuard(val config: String) : PrivacyMode {
        override fun toString() = "WireGuard"
    }

    /** Nothing connects until the mode changes, as when saved secrets couldn't be read. */
    data class Hold(val reason: String) : PrivacyMode
}

/**
 * Where the privacy mode stands. [mode] is direct, socks5 or wireguard; [state] is direct,
 * connecting, connected, reconnecting, blocked, error or stopped, with [reason] when it fails.
 */
data class NetworkHealth(
    val mode: String,
    val state: String,
    val reason: String?,
    val endpoint: String?,
    val trafficAllowed: Boolean,
    val killSwitchEngaged: Boolean,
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

    /** The subtitle files that belong to video [file], with their language and flags. */
    fun subtitles(infoHash: String, file: Int): List<TorrentSubtitle> = emptyList()

    /**
     * Downloads subtitle [file] behind the playhead, waiting up to [timeoutSecs], and serves it
     * as text. Calls sharing [request] stop together at [cancelSubtitles].
     */
    fun subtitleUrl(infoHash: String, file: Int, timeoutSecs: Int, request: Long): SubtitleStream =
        throw StreamException("This engine serves no subtitles.", notFound = true)

    /** Stops [request]'s subtitle downloads and forgets it; call it once they are done too. */
    fun cancelSubtitles(request: Long) {}

    fun reportPosition(positionMs: Long, durationMs: Long?)

    fun stopPlayback()

    fun stats(infoHash: String): TorrentStats

    /** Where the complete file was saved, once it has been. The app may move it. */
    fun savedFile(infoHash: String, file: Int): String?

    /** Why a complete file has no saved copy yet, such as "saving" or an error; null once saved. */
    fun saveState(infoHash: String, file: Int): String? = null

    fun download(infoHash: String, file: Int)

    /** Downloads the start and end of a file behind the one playing, so it starts at once when it plays next. */
    fun prefetch(infoHash: String, file: Int)

    /** Stops what [prefetch] asked for; what it downloaded stays. */
    fun stopPrefetch(infoHash: String, file: Int)

    fun remove(infoHash: String)

    fun torrents(): List<String>

    fun storeBytes(): Long

    /** Takes effect at once, for every torrent. */
    fun setRules(rules: NetworkRules)

    fun setPrivacy(mode: PrivacyMode): NetworkHealth

    fun networkHealth(): NetworkHealth

    fun search(query: String, mode: SearchMode): List<TorrentHit>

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

open class CatalogException(message: String) : Exception(message)

/** A newer search replaced this one before it was answered. Not an error to show. */
class CatalogSupersededException : CatalogException("A newer search replaced this one.")

/** The query or id isn't one the catalog takes, or it doesn't know the item: asking again won't help. */
class CatalogRefusedException(message: String) : CatalogException(message)

/** The service refused the key, or there is none. */
class CatalogKeyException(message: String) : CatalogException(message)

/** The online music catalog. Calls block, so call them from a background dispatcher. */
interface MusicCatalog {
    /** Throws [CatalogSupersededException] when a later search or [cancelSearch] replaced it first. */
    fun searchArtists(query: String): List<CatalogArtist>

    /** Drops any search still queued or waiting for an answer. */
    fun cancelSearch() {}

    fun artistAlbums(artistId: String): List<CatalogAlbum>

    fun album(albumId: String): CatalogAlbumDetail

    /** A photo of the artist, or null when no service has one. */
    fun artistPhoto(artistId: String): String? = null

    /**
     * MusicBrainz artists matching [query], for background lookups: unlike [searchArtists], it
     * neither cancels nor is cancelled by the user's search. Empty where there is no MusicBrainz.
     */
    fun lookupMusicBrainzArtists(query: String): List<CatalogArtist> = emptyList()

    /** Artists listeners often play next to the one with MusicBrainz id [mbid], most similar first. */
    fun similarArtists(mbid: String): List<SimilarArtist> = emptyList()
}

/** An artist similar to another; [score] only orders one answer. */
data class SimilarArtist(val mbid: String, val name: String, val score: Double)

enum class VideoKind { Movie, Show }

/** A movie or show from a search or a trending list. Ids are TMDB's, unique within [kind]. */
data class VideoHit(
    val id: Long,
    val kind: VideoKind,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
)

data class CastMember(val name: String, val character: String?, val photoUrl: String?)

data class MovieDetail(
    val id: Long,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val runtimeMin: Int?,
    val genres: List<String>,
    val cast: List<CastMember>,
    val imdbId: String?,
)

/** A season as its show's page lists it; season 0 holds specials. */
data class SeasonSummary(
    val number: Int,
    val title: String,
    val episodeCount: Int,
    val year: Int?,
    val overview: String?,
    val posterUrl: String?,
)

data class ShowDetail(
    val id: Long,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val overview: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val genres: List<String>,
    val cast: List<CastMember>,
    val imdbId: String?,
    val seasons: List<SeasonSummary>,
)

data class EpisodeDetail(
    val id: Long,
    val season: Int,
    val number: Int,
    val title: String,
    val overview: String?,
    val stillUrl: String?,
    val airDate: String?,
    val runtimeMin: Int?,
    val guestStars: List<CastMember>,
)

data class SeasonDetail(
    val id: Long,
    val number: Int,
    val title: String,
    val overview: String?,
    val posterUrl: String?,
    val episodes: List<EpisodeDetail>,
)

/** A book from an Open Library search. [workId] is Open Library's, as `OL66554W`. */
data class BookHit(val workId: String, val title: String, val author: String?, val year: Int?, val coverUrl: String?)

/** What a work's own record adds to a search hit: its description and cover. */
data class BookDetail(val workId: String, val title: String, val description: String?, val coverUrl: String?)

/** The online book catalog, Open Library. Calls block, so call them from a background dispatcher. */
interface BookCatalog {
    /** Throws [CatalogSupersededException] when a later search or [cancelSearch] replaced it first. */
    fun search(query: String): List<BookHit>

    /** Drops any search still queued or waiting for an answer. */
    fun cancelSearch() {}

    /** Works titled [title], by [author] when given, for background lookups: it neither cancels nor is cancelled by the user's search. */
    fun lookup(title: String, author: String?): List<BookHit>

    /** Throws [CatalogRefusedException] when Open Library doesn't know the work. */
    fun work(workId: String): BookDetail
}

/** Other catalogs' ids for a movie or show, as subtitle services take them. */
data class ExternalIds(val imdbId: String?, val tvdbId: Long?)

/** The online video catalog, TMDB. Calls block, so call them from a background dispatcher. */
interface VideoCatalog {
    /** Throws [CatalogSupersededException] when a later search or [cancelSearch] replaced it first. */
    fun searchMovies(query: String, year: Int? = null): List<VideoHit>

    /** As [searchMovies]; [year] is the year of first broadcast. */
    fun searchShows(query: String, year: Int? = null): List<VideoHit>

    /** Movies and shows together, best match first, as one search. */
    fun searchVideos(query: String): List<VideoHit> = searchMovies(query) + searchShows(query)

    /** Drops any search still queued or waiting for an answer. */
    fun cancelSearch() {}

    /** Like [searchMovies] for background lookups: it neither cancels nor is cancelled by the user's search. */
    fun lookupMovies(query: String, year: Int? = null): List<VideoHit>

    fun lookupShows(query: String, year: Int? = null): List<VideoHit>

    fun movie(id: Long): MovieDetail

    fun show(id: Long): ShowDetail

    fun season(showId: Long, number: Int): SeasonDetail

    /** This week's most watched. */
    fun trending(kind: VideoKind): List<VideoHit>

    fun externalIds(kind: VideoKind, id: Long): ExternalIds

    /** Asks TMDB, past the cache, whether it takes the key. Throws [CatalogKeyException] when it doesn't. */
    fun checkKey() {}
}

/** What to look subtitles up by. The file hash goes first, then [imdbId], then [title] if neither finds any. */
data class SubtitleQuery(
    val fileHash: String? = null,
    /** The movie's IMDb id, or the show's for an episode, as `tt0133093`. */
    val imdbId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val title: String? = null,
    val year: Int? = null,
    /** Codes such as `en` or `pt-br`, preferred first; empty means any. */
    val languages: List<String> = emptyList(),
)

/** A subtitle file found online. [hashMatch] means it was made for this very file, so it is in sync. */
data class SubtitleHit(
    val fileId: Long,
    val language: String,
    val release: String,
    val downloadCount: Long,
    val hashMatch: Boolean,
    val hearingImpaired: Boolean,
    val machineTranslated: Boolean,
    /** Made for the same release as the video, such as the same YTS or BluRay encode, so likely in sync. */
    val sameRelease: Boolean = false,
)

/** What a download left of today's quota; [resetTime] reads like `22 hours and 11 minutes`. */
data class SubtitleDownload(val remaining: Int, val resetTime: String?)

/** Today's subtitle downloads are used up. A message to show, not an error. */
class SubtitleQuotaException(message: String, val resetTime: String?) : CatalogException(message)

/** OpenSubtitles. Calls block, so call them from a background dispatcher. */
interface SubtitleSearch {
    /** Throws [CatalogKeyException] when the key is refused, [CatalogException] when OpenSubtitles doesn't answer. */
    fun search(query: SubtitleQuery): List<SubtitleHit>

    /** Saves file [fileId] at [dest]. It counts against the daily quota; throws [SubtitleQuotaException] when that is out. */
    fun download(fileId: Long, dest: String): SubtitleDownload
}

/** Starts streaming with its files under [dataDir], its traffic going through [privacy]. Fails like [loadStreamingEngine]. */
expect fun startStreaming(dataDir: String, privacy: PrivacyMode = PrivacyMode.Direct): Streaming

/** The first server of a WireGuard configuration. Throws [StreamException] saying what is wrong. */
expect fun checkWireGuard(config: String): String?

/** Opens the catalog, keeping its answers under [cacheDir] so pages already seen load offline. */
expect fun openMusicCatalog(cacheDir: String? = null): MusicCatalog

/**
 * Opens TMDB with [apiKey], a v3 key or a v4 read token, keeping answers under [cacheDir].
 * Throws [CatalogException] for a blank or malformed key, and fails like [loadStreamingEngine].
 */
expect fun openVideoCatalog(apiKey: String, cacheDir: String? = null): VideoCatalog

/** Opens Open Library, keeping its answers under [cacheDir]. Fails like [loadStreamingEngine]. */
expect fun openBookCatalog(cacheDir: String? = null): BookCatalog

/** Opens OpenSubtitles with [apiKey]. Throws [CatalogKeyException] for a blank or malformed key, and fails like [loadStreamingEngine]. */
expect fun openSubtitleSearch(apiKey: String): SubtitleSearch

/** The OpenSubtitles hash of a file of [size] bytes from its first and last 64 KiB; null for a file under 64 KiB. */
expect fun subtitleHash(size: Long, head: ByteArray, tail: ByteArray): String?
