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

/**
 * Keeps the engine in step with the player: the streamed track's pieces at the playhead come
 * first, and each streamed file moves into the cache once it is complete, so its next play
 * is local.
 */
class StreamFollower(
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val cache: MediaCache,
) {
    private data class Pending(val id: MediaId, val stream: Playable.Stream)

    private var playing: Pending? = null
    private val pending = linkedMapOf<MediaId, Pending>()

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
    }

    /** Points the engine at what the player is playing and reports its position. */
    fun step(state: PlayerState) {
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

    /** Moves every streamed file that has finished into the cache. */
    fun collect() {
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
    }
}
