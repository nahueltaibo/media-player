package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredTorrent
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource

/** File operations the cache needs, kept apart so the rules run in common tests. */
interface CacheFiles {
    fun exists(path: String): Boolean

    fun size(path: String): Long

    /** Moves [from] into the cache folder as [name] and returns its new path. */
    fun moveIn(from: String, name: String): String

    fun delete(path: String)
}

/** How one item plays now, best first: a file on the device, else a download or a torrent stream. */
sealed interface PlaySource {
    data class Local(val path: String) : PlaySource

    data class Stream(val infoHash: String, val file: Int) : PlaySource

    /** A direct download, such as a podcast episode's enclosure. */
    data class Remote(val url: String) : PlaySource {
        /**
         * The address to fetch. Android allows no cleartext traffic, so an `http://` enclosure is
         * asked for over https, which most podcast hosts and their tracking links also serve.
         */
        fun uri(): String = secure(url)

        /** [uri] differs from the feed's address: when it fails, only an insecure connection would do. */
        val upgraded: Boolean get() = uri() != url
    }

    companion object {
        /** [url] with `http://` made `https://`; anything else as it is. */
        fun secure(url: String): String =
            if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring("http://".length) else url

        /** What an episode row says when its https address failed and only http might work. */
        const val INSECURE_MESSAGE = "This episode needs an insecure connection"
    }
}

/**
 * Picks where an item plays from: a user file, then a cached file, then a direct download, then
 * its torrent. A cached file that has gone missing is forgotten, so the item streams again.
 */
class SourceResolver(
    private val library: MediaLibrary,
    private val streaming: Streaming?,
    private val files: CacheFiles,
    private val now: () -> Long,
) {
    fun playable(id: MediaId): PlaySource? {
        val sources = library.sources(id).map { it.source }
        sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.let { return PlaySource.Local(it.path) }
        for (cached in sources.filterIsInstance<MediaSource.CachedFile>()) {
            if (files.exists(cached.path)) return PlaySource.Local(cached.path)
            library.removeSource(id, cached)
        }
        // A download needs no engine.
        sources.firstNotNullOfOrNull { it as? MediaSource.Remote }?.let { return PlaySource.Remote(it.url) }
        if (streaming == null) return null
        return sources.firstNotNullOfOrNull { it as? MediaSource.TorrentFile }
            ?.let { PlaySource.Stream(it.infoHash, it.fileIndex) }
    }

    /** A URI a player opens: the file's path, or a loopback stream URL. Blocks while a torrent is added. */
    fun uri(id: MediaId): String? = when (val p = playable(id)) {
        is PlaySource.Local -> p.path
        is PlaySource.Remote -> p.uri()
        is PlaySource.Stream -> runCatching {
            ensureAdded(p.infoHash)
            streaming!!.streamUrl(p.infoHash, p.file)
        }.getOrNull()
        null -> null
    }

    /** Adds the torrent if this run hasn't yet, from the link it was first opened with. */
    fun ensureAdded(infoHash: String): TorrentInfo {
        val engine = streaming ?: throw IllegalStateException("Streaming isn't available")
        engine.added(infoHash)?.let { return it }
        val link = library.torrent(infoHash)?.link ?: "magnet:?xt=urn:btih:$infoHash"
        return engine.open(link, ADD_TIMEOUT_SECS)
    }

    /** Opens [link], remembering it so the torrent comes back after a restart. */
    fun open(link: String, timeoutSecs: Int = ADD_TIMEOUT_SECS): TorrentInfo {
        val engine = streaming ?: throw IllegalStateException("Streaming isn't available")
        val info = engine.open(link, timeoutSecs)
        library.saveTorrent(StoredTorrent(info.infoHash, link, info.name), now())
        return info
    }

    companion object {
        const val ADD_TIMEOUT_SECS = 60
    }
}
