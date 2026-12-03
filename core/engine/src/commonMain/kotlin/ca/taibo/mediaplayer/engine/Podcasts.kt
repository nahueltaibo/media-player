package ca.taibo.mediaplayer.engine

/** A podcast as search and trending give it. [id] is the app's, from its feed address. */
data class PodcastHit(val id: String, val title: String, val author: String?, val artworkUrl: String?, val feedUrl: String)

/** One episode of a feed. [id] is the app's, from the feed address and [guid]. */
data class FeedEpisode(
    val id: String,
    val guid: String,
    val title: String,
    val publishedAtMs: Long?,
    val enclosureUrl: String,
    val enclosureType: String?,
    val enclosureLength: Long?,
    val durationMs: Long?,
    val artworkUrl: String?,
    val description: String?,
)

/** A podcast's feed: the show and the episodes it could use, in feed order. */
data class PodcastFeed(
    val id: String,
    val feedUrl: String,
    val title: String,
    val author: String?,
    val artworkUrl: String?,
    val description: String?,
    val episodes: List<FeedEpisode>,
)

/** The address isn't a podcast feed, or its host refused it: "This feed can't be read". */
class FeedUnreadableException(message: String = "This feed can't be read") : CatalogException(message)

/** iTunes search, Podcast Index trending and RSS feeds. Calls block, so call them from a background dispatcher. */
interface PodcastCatalog {
    /** Throws [CatalogSupersededException] when a later search or [cancelSearch] replaced it first. */
    fun search(query: String): List<PodcastHit>

    fun cancelSearch() {}

    /** Empty without a Podcast Index key. */
    fun trending(max: Int): List<PodcastHit>

    /**
     * The feed at [url], from a copy under an hour old unless [force]. Throws
     * [FeedUnreadableException] when it isn't a feed, [CatalogException] when its host doesn't answer.
     */
    fun feed(url: String, force: Boolean = false): PodcastFeed
}

/**
 * Opens the podcast catalog, keeping answers under [cacheDir]. It needs no torrent engine.
 * Trending needs Podcast Index's [apiKey] and [apiSecret]. Fails like [loadStreamingEngine].
 */
expect fun openPodcastCatalog(cacheDir: String? = null, apiKey: String? = null, apiSecret: String? = null): PodcastCatalog

/** How far a [FileDownload] is; [totalBytes] once the host says. */
data class DownloadProgress(val bytes: Long, val totalBytes: Long?)

/**
 * A download failed; [status] is the host's HTTP status when it answered with an error, and
 * [connection] is set when the host refused the connection or its TLS handshake failed.
 */
class DownloadFailedException(message: String, val status: Int?, val connection: Boolean = false) : Exception(message)

/** A download was cancelled; what came so far is kept for the next try. */
class DownloadCancelledException : Exception("The download was cancelled.")

/** One file fetched over HTTP, resuming an earlier try's `.part` file. */
interface FileDownload {
    /** Blocks until the file is complete. Throws [DownloadFailedException] or [DownloadCancelledException]. */
    fun run()

    fun progress(): DownloadProgress

    fun cancel()
}

/** A download of [url] to [destPath]; nothing happens until [FileDownload.run]. Fails like [loadStreamingEngine]. */
expect fun fileDownload(url: String, destPath: String): FileDownload
