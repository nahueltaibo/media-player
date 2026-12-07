package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource

/**
 * Streamed files that finished downloading, kept under [limitBytes] together with the engine's
 * piece store. Over the limit, torrents with nothing left to stream
 * go first, then cached files, least recently played first. Pinned files and what is playing
 * are never evicted. Without the engine ([streaming] null) it keeps files only.
 */
class MediaCache(
    private val library: MediaLibrary,
    private val streaming: Streaming?,
    internal val files: CacheFiles,
    private val now: () -> Long,
    limitBytes: Long? = null,
    private val log: (String) -> Unit = {},
    /** What plays now, in the music player or a video, besides any id a caller passes. */
    private val playing: () -> Set<MediaId> = { emptySet() },
    /** Told of each file moved into the cache, with its new path. It must not block. */
    private val admitted: (MediaId, String) -> Unit = { _, _ -> },
) {
    private fun protectedIds(playing: MediaId?): Set<MediaId> = this.playing() + setOfNotNull(playing)

    var limitBytes: Long = limitBytes ?: library.setting(LIMIT_KEY)?.toLongOrNull() ?: DEFAULT_LIMIT_BYTES
        private set

    /** Saves a new limit and evicts down to it at once. */
    fun setLimit(bytes: Long, playing: MediaId?, playingHash: String?) {
        limitBytes = bytes
        library.saveSetting(LIMIT_KEY, bytes.toString())
        enforce(playing, playingHash)
    }

    /**
     * Deletes every cached file that isn't pinned or playing, and every torrent but the
     * playing one. Tracks stream again from their torrents when next played.
     */
    /**
     * Forgets [id]'s cached file, as when the user moved it to another torrent: it streams the new
     * one next. A file playing now is deleted at the next [enforce] once it isn't.
     */
    fun forget(id: MediaId, playing: MediaId?) = drop(id, playing, "for another version")

    /**
     * Deletes [id]'s downloaded file, as when the user removes the download; it streams again
     * when next played. A file playing now is deleted at the next [enforce] once it isn't.
     */
    fun remove(id: MediaId) = drop(id, null, "as the user asked")

    private fun drop(id: MediaId, playing: MediaId?, why: String) {
        for (cached in library.sources(id).map { it.source }.filterIsInstance<MediaSource.CachedFile>()) {
            library.removeSource(id, cached)
            if (id in protectedIds(playing)) orphans[cached.path] = id else files.delete(cached.path)
            log("Dropped $id's cached file $why")
        }
    }

    private val orphans = mutableMapOf<String, MediaId>()

    fun clear(playing: MediaId?, playingHash: String?) {
        val keep = protectedIds(playing)
        orphans.filterValues { it !in keep }.keys.forEach {
            files.delete(it)
            orphans.remove(it)
        }
        streaming?.let { engine ->
            for (hash in engine.torrents()) {
                if (hash != playingHash) runCatching { engine.remove(hash) }
            }
        }
        for (entry in library.cacheEntries()) {
            if (entry.pinned || entry.itemId in keep) continue
            files.delete(entry.path)
            library.removeSource(entry.itemId, MediaSource.CachedFile(entry.path))
        }
    }

    /** Moves a complete download into the cache as [id]'s file; false when it is cached already or larger than the limit. */
    fun admit(id: MediaId, savedPath: String): Boolean = admit(id, savedPath, pinned = false)

    /**
     * As [admit]; a [pinned] file, one the user asked to download, is never evicted and may be
     * over the limit.
     */
    fun admit(id: MediaId, savedPath: String, pinned: Boolean): Boolean {
        if (library.sources(id).any { it.source is MediaSource.CachedFile }) return false
        // A file over the limit would evict everything else and still not fit, so it keeps streaming,
        // unless the user asked to download it.
        val bytes = files.size(savedPath)
        if (!pinned && bytes > limitBytes && !library.keptNow(id.value)) {
            log("Not caching $id: ${bytes / MB} MB is over the ${limitBytes / MB} MB limit")
            return false
        }
        val extension = savedPath.substringAfterLast('.', "").takeIf { it.length in 1..5 }
        val name = id.value.replace(Regex("[^A-Za-z0-9._-]"), "_") + (extension?.let { ".$it" } ?: "")
        val path = files.moveIn(savedPath, name)
        library.addSource(id, StoredSource(MediaSource.CachedFile(path), files.size(path), pinned = pinned, now()))
        log("Cached $id: ${bytes / MB} MB")
        admitted(id, path)
        return true
    }

    fun usedBytes(): Long = library.cacheEntries().sumOf { it.sizeBytes } + (streaming?.storeBytes() ?: 0)

    /**
     * Drops torrents whose files are all cached, then evicts until under the limit.
     * [playing] is the item playing now and [playingHash] its torrent, if it streams; [keep]
     * holds torrents still downloading for the queue, and [keepItems] cached files about to play.
     */
    fun enforce(playing: MediaId?, playingHash: String?, keep: Set<String> = emptySet(), keepItems: Set<MediaId> = emptySet()) {
        streaming?.let { engine ->
            val inUse = library.torrentsInUse()
            for (hash in engine.torrents()) {
                if (hash != playingHash && hash !in inUse && hash !in keep) runCatching { engine.remove(hash) }
            }
        }
        val playingNow = protectedIds(playing)
        orphans.filterValues { it !in playingNow }.keys.forEach {
            files.delete(it)
            orphans.remove(it)
        }
        var used = usedBytes()
        if (used <= limitBytes) return
        for (entry in library.cacheEntries()) {
            if (used <= limitBytes) break
            if (entry.pinned || entry.itemId in playingNow || entry.itemId in keepItems) continue
            files.delete(entry.path)
            library.removeSource(entry.itemId, MediaSource.CachedFile(entry.path))
            used -= entry.sizeBytes
        }
    }

    companion object {
        const val DEFAULT_LIMIT_BYTES = 5L * 1024 * 1024 * 1024
        private const val MB = 1024L * 1024
        private const val GB = 1024 * MB

        /** The limits Settings offers. */
        val LIMITS = listOf(1, 2, 5, 10, 20).map { it * GB }
        private const val LIMIT_KEY = "cache.limit_bytes"
    }
}
