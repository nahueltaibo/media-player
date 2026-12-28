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

/** How one item plays now, best first: a file on the device, the user's server, else a torrent stream. */
sealed interface PlaySource {
    data class Local(val path: String) : PlaySource

    /** From the user's media server. */
    data object Server : PlaySource

    data class Stream(val infoHash: String, val file: Int) : PlaySource
}

/**
 * Picks where an item plays from: a user file, then a cached file, then the user's server, then its
 * torrent. A cached file that has gone missing is forgotten, so the item streams again.
 */
class SourceResolver(
    private val library: MediaLibrary,
    private val streaming: Streaming?,
    private val files: CacheFiles,
    /** The user's media server; null where the app can't use one. */
    private val server: ServerSource? = null,
    private val now: () -> Long,
) {
    /** Where [id] plays from now. Without [fromServer] the server is left out, as a download needs the torrent. */
    fun playable(id: MediaId, fromServer: Boolean = true): PlaySource? {
        val sources = library.sources(id).map { it.source }
        sources.firstNotNullOfOrNull { it as? MediaSource.UserFile }?.let { return PlaySource.Local(it.path) }
        for (cached in sources.filterIsInstance<MediaSource.CachedFile>()) {
            if (files.exists(cached.path)) return PlaySource.Local(cached.path)
            library.removeSource(id, cached)
        }
        if (fromServer && server?.holds(id) == true) return PlaySource.Server
        if (streaming == null) return null
        return sources.firstNotNullOfOrNull { it as? MediaSource.TorrentFile }
            ?.let { PlaySource.Stream(it.infoHash, it.fileIndex) }
    }

    /**
     * A URI a player opens: the file's path, the server's URL or a loopback stream URL. Blocks while
     * the server answers or a torrent is added. A server that doesn't answer gives way to the torrent,
     * except for the video it is playing: that is null until it answers again.
     */
    fun uri(id: MediaId): String? {
        val best = playable(id, fromServer = false)
        if (best is PlaySource.Local) return best.path
        server?.open(id)?.let { return it }
        if (server?.keeps(id) == true) return null
        return best?.let(::uriOf)
    }

    /** As [uri], but the server's file unchanged and with nothing started there, to read parts of it. */
    fun fileUri(id: MediaId): String? = when (val p = playable(id)) {
        PlaySource.Server -> server?.original(id)?.url
        else -> p?.let(::uriOf)
    }

    /** The server's file for [id]. Blocks while the server answers. */
    fun serverFile(id: MediaId): ServerFile? = server?.original(id)

    /** True when [id] plays from the server, which was just asked; false within seconds when it can't be reached. */
    suspend fun serverAnswers(id: MediaId): Boolean =
        server != null && playable(id, fromServer = false) !is PlaySource.Local && server.answers(id)

    private fun uriOf(source: PlaySource): String? = when (source) {
        is PlaySource.Local -> source.path
        is PlaySource.Stream -> runCatching {
            ensureAdded(source.infoHash)
            streaming!!.streamUrl(source.infoHash, source.file)
        }.getOrNull()
        PlaySource.Server -> null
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
