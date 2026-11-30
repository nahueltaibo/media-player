package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource

/**
 * Streamed files that finished downloading, kept under [limitBytes] together with the engine's
 * piece store. Over the limit, torrents with nothing left to stream go first, then cached
 * files, least recently played first. Pinned files and what is playing are never evicted.
 */
class MediaCache(
    private val library: MediaLibrary,
    private val streaming: Streaming,
    private val files: CacheFiles,
    private val now: () -> Long,
    val limitBytes: Long = DEFAULT_LIMIT_BYTES,
) {
    /** Moves a complete download into the cache as [id]'s file. */
    fun admit(id: MediaId, savedPath: String) {
        if (library.sources(id).any { it.source is MediaSource.CachedFile }) return
        val extension = savedPath.substringAfterLast('.', "").takeIf { it.length in 1..5 }
        val name = id.value.replace(Regex("[^A-Za-z0-9._-]"), "_") + (extension?.let { ".$it" } ?: "")
        val path = files.moveIn(savedPath, name)
        library.addSource(id, StoredSource(MediaSource.CachedFile(path), files.size(path), pinned = false, now()))
    }

    fun usedBytes(): Long = library.cacheEntries().sumOf { it.sizeBytes } + streaming.storeBytes()

    /**
     * Drops torrents whose files are all cached, then evicts until under the limit.
     * [playing] is the item playing now and [playingHash] its torrent, if it streams.
     */
    fun enforce(playing: MediaId?, playingHash: String?) {
        val inUse = library.torrentsInUse()
        for (hash in streaming.torrents()) {
            if (hash != playingHash && hash !in inUse) runCatching { streaming.remove(hash) }
        }
        var used = usedBytes()
        if (used <= limitBytes) return
        for (entry in library.cacheEntries()) {
            if (used <= limitBytes) break
            if (entry.pinned || entry.itemId == playing) continue
            files.delete(entry.path)
            library.removeSource(entry.itemId, MediaSource.CachedFile(entry.path))
            used -= entry.sizeBytes
        }
    }

    companion object {
        const val DEFAULT_LIMIT_BYTES = 5L * 1024 * 1024 * 1024
    }
}
