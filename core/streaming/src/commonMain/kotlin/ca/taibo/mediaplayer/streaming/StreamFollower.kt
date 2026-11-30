package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the engine in step with the player: the streamed track's pieces at the playhead come
 * first, the next streamed tracks in the queue download behind it, and each streamed file
 * moves into the cache once it is complete, so its next play is local.
 */
class StreamFollower(
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val cache: MediaCache,
    private val now: () -> Long,
) {
    private data class Pending(val id: MediaId, val stream: Playable.Stream)

    private val lock = Mutex()
    private var playing: Pending? = null
    private val pending = linkedMapOf<MediaId, Pending>()
    private val failedAt = mutableMapOf<MediaId, Long>()

    /** Runs until [scope] ends. */
    fun follow(player: Player, scope: CoroutineScope) {
        scope.launch(Dispatchers.Default) {
            var ticks = 0
            while (isActive) {
                runCatching { step(player.state.value) }
                if (ticks++ % CHECK_EVERY == 0) runCatching { collect() }
                delay(TICK_MS)
            }
        }
        // Apart from the playhead loop: adding another album's torrent can block for a minute.
        scope.launch(Dispatchers.Default) {
            while (isActive) {
                runCatching { ahead(player.state.value) }
                delay(AHEAD_EVERY_MS)
            }
        }
    }

    /** Points the engine at what the player is playing and reports its position. */
    suspend fun step(state: PlayerState) = lock.withLock {
        val id = state.current?.track?.id
        val now = id?.let { current ->
            playing?.takeIf { it.id == current }
                ?: (sources.playable(current) as? Playable.Stream)?.let { Pending(current, it) }
        }
        if (now != playing) {
            if (now == null) {
                streaming.stopPlayback()
            } else {
                streaming.play(now.stream.infoHash, now.stream.file)
                // The player reads only a buffer ahead; the rest must come for the file to be cached.
                streaming.download(now.stream.infoHash, now.stream.file)
                pending[now.id] = now
            }
            playing = now
        }
        if (now != null) streaming.reportPosition(state.positionMs, state.durationMs)
    }

    /** Downloads the next [AHEAD] streamed tracks after the current one. */
    suspend fun ahead(state: PlayerState) {
        if (state.current == null) return
        state.upNext.take(AHEAD).forEach { fetch(it.track.id) }
    }

    /**
     * Downloads [id] in full in the background, so it reaches the cache. False when it doesn't
     * stream or its torrent didn't answer; that is retried only after [RETRY_MS].
     */
    suspend fun fetch(id: MediaId): Boolean {
        if (lock.withLock { id in pending }) return true
        val stream = sources.playable(id) as? Playable.Stream ?: return false
        if (lock.withLock { failedAt[id]?.let { now() - it < RETRY_MS } == true }) return false
        val started = runCatching {
            sources.ensureAdded(stream.infoHash)
            streaming.download(stream.infoHash, stream.file)
        }.isSuccess
        lock.withLock {
            if (started) {
                pending[id] = Pending(id, stream)
                failedAt.remove(id)
            } else {
                failedAt[id] = now()
            }
        }
        return started
    }

    /** Moves every streamed file that has finished into the cache. */
    suspend fun collect() = lock.withLock {
        val done = mutableListOf<MediaId>()
        for ((id, p) in pending) {
            val info = streaming.added(p.stream.infoHash) ?: continue
            val size = info.files.firstOrNull { it.index == p.stream.file }?.sizeBytes ?: continue
            val have = streaming.stats(p.stream.infoHash).fileBytes.getOrNull(p.stream.file) ?: continue
            if (have < size) continue
            val saved = streaming.savedFile(p.stream.infoHash, p.stream.file) ?: continue
            cache.admit(id, saved)
            done += id
        }
        done.forEach(pending::remove)
        if (done.isNotEmpty()) cache.enforce(playing?.id, playing?.stream?.infoHash)
    }

    private companion object {
        const val TICK_MS = 1_000L
        const val CHECK_EVERY = 3
        const val AHEAD = 2
        const val AHEAD_EVERY_MS = 5_000L
        const val RETRY_MS = 2 * 60_000L
    }
}
