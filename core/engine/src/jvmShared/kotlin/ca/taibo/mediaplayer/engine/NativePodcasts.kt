package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.Download
import ca.taibo.mediaplayer.engine.ffi.DownloadException as FfiDownloadException
import ca.taibo.mediaplayer.engine.ffi.PodcastCatalog as FfiPodcastCatalog
import ca.taibo.mediaplayer.engine.ffi.PodcastException as FfiPodcastException
import ca.taibo.mediaplayer.engine.ffi.PodcastHit as FfiPodcastHit

private class NativePodcastCatalog(private val catalog: FfiPodcastCatalog) : PodcastCatalog {
    override fun search(query: String) = podcastCall { catalog.search(query).map { it.toHit() } }

    override fun cancelSearch() = catalog.cancelSearch()

    override fun trending(max: Int) = podcastCall { catalog.trending(max.coerceAtLeast(1).toUInt()).map { it.toHit() } }

    override fun feed(url: String, force: Boolean) = podcastCall {
        val f = catalog.feed(url, force)
        PodcastFeed(
            f.id, f.feedUrl, f.title, f.author, f.artworkUrl, f.description,
            f.episodes.map {
                FeedEpisode(
                    it.id, it.guid, it.title, it.publishedAtMs, it.enclosureUrl, it.enclosureType,
                    it.enclosureLength?.toLong(), it.durationMs?.toLong(), it.artworkUrl, it.description,
                )
            },
        )
    }
}

private fun FfiPodcastHit.toHit() = PodcastHit(id, title, author, artworkUrl, feedUrl)

private fun <T> podcastCall(block: () -> T): T = try {
    block()
} catch (e: FfiPodcastException) {
    throw when (e) {
        is FfiPodcastException.Refused -> CatalogRefusedException(e.reason)
        is FfiPodcastException.Failed -> CatalogException(e.reason)
        is FfiPodcastException.Unreadable -> FeedUnreadableException(e.reason)
        is FfiPodcastException.Superseded -> CatalogSupersededException()
    }
}

actual fun openPodcastCatalog(cacheDir: String?, apiKey: String?, apiSecret: String?): PodcastCatalog = try {
    NativePodcastCatalog(podcastCall { FfiPodcastCatalog(cacheDir, apiKey?.ifBlank { null }, apiSecret?.ifBlank { null }) })
} catch (e: CatalogException) {
    throw e
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}

private class NativeFileDownload(private val download: Download) : FileDownload {
    override fun run() = try {
        download.run()
    } catch (e: FfiDownloadException) {
        throw when (e) {
            is FfiDownloadException.Failed -> DownloadFailedException(e.reason, e.status?.toInt(), e.connection)
            is FfiDownloadException.Cancelled -> DownloadCancelledException()
        }
    }

    override fun progress(): DownloadProgress = download.progress().let { DownloadProgress(it.bytes.toLong(), it.total?.toLong()) }

    override fun cancel() = download.cancel()
}

actual fun fileDownload(url: String, destPath: String): FileDownload = try {
    NativeFileDownload(Download(url, destPath))
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}
