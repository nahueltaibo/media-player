package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/** Replaces a stalled stream's torrent. True when [track] now streams from another one. */
fun interface StreamFallback {
    suspend fun replace(track: MediaId, stalledHash: String): Boolean
}

/**
 * One background resolve: the torrents it newly added, for its caller to remove, and the work it
 * spent. A torrent whose open finishes after [close] goes to [discard] instead.
 */
class BackgroundRun(private val discard: suspend (String) -> Unit) {
    private val mutex = Mutex()
    private val hashes = mutableSetOf<String>()
    private var closed = false

    @Volatile
    var searches = 0
        set

    /** True once a torrent was probed: the run then counts as a full resolve. */
    @Volatile
    var probed = false
        set

    suspend fun opened(hash: String) {
        if (mutex.withLock { if (!closed) hashes += hash; closed }) discard(hash)
    }

    /** The torrents added so far; later ones are discarded as they come. */
    suspend fun close(): Set<String> = mutex.withLock {
        closed = true
        hashes.toSet()
    }
}
