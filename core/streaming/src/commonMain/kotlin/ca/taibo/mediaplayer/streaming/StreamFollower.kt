package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * Keeps the engine in step with the player: the streamed track's pieces at the playhead come
 * first, the next streamed tracks in the queue download behind it, and each streamed file
 * moves into the cache once it is complete, so its next play is local. A stream that keeps the
 * player waiting moves to another torrent through [fallback]. An open video takes the engine
 * from the music, which it pauses anyway.
 */
class StreamFollower(
    private val streaming: Streaming,
    private val sources: SourceResolver,
    private val cache: MediaCache,
    private val now: () -> Long,
    private val fallback: StreamFallback? = null,
    private val log: (String) -> Unit = {},
) {
    private data class Pending(val id: MediaId, val stream: Playable.Stream)

    private val lock = Mutex()
    private var playing: Pending? = null
    private var prefetched: Pending? = null

    // What plays, streamed or from a file: eviction must never delete it mid-play.
    @Volatile
    private var current: MediaId? = null

    /** What plays now, streamed or from a file. */
    fun playingItem(): MediaId? = current

    private val pending = linkedMapOf<MediaId, Pending>()
    private val failedAt = mutableMapOf<MediaId, Long>()
    private var waitingSince: Long? = null
    private val stallsHandled = mutableSetOf<Pair<MediaId, String>>()
    private val unsaved = mutableMapOf<MediaId, Pair<String, Long>>()
    private val deciles = mutableMapOf<MediaId, Int>()
    private val _isStreaming = MutableStateFlow(false)

    /** True while a streamed track is playing, so background checks keep off the network. */
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    /** Torrents playing or downloading for the queue, which nothing else may remove. */
    suspend fun busyHashes(): Set<String> = lock.withLock {
        (listOfNotNull(playing, prefetched) + pending.values).map { it.stream.infoHash }.toSet()
    }

    /** Runs until [scope] ends. */
    fun follow(player: Player, scope: CoroutineScope, video: VideoPlayback? = null) {
        // A video opening is followed at once, not on the next tick: the engine then fetches its head and index first.
        if (video != null) {
            scope.launch(Dispatchers.Default) {
                video.state.map { it.item?.id }.distinctUntilChanged().collect { id ->
                    if (id != null) runCatching { step(video.state.value) }
                }
            }
        }
        scope.launch(Dispatchers.Default) {
            var ticks = 0
            while (isActive) {
                val watching = video?.state?.value?.takeIf { it.item != null }
                val state = player.state.value
                val stall = if (watching != null) {
                    runCatching { step(watching) }
                    runCatching { stalled(watching) }.getOrNull()
                } else {
                    runCatching { step(state) }
                    runCatching { stalled(state) }.getOrNull()
                }
                if (stall != null && fallback != null) {
                    launch {
                        if (!runCatching { fallback.replace(stall.first, stall.second) }.getOrDefault(false)) return@launch
                        val item = watching?.item
                        val open = video?.state?.value
                        if (item != null && open != null && open.item?.id == item.id) {
                            video.play(item, open.positionMs)
                        } else if (item == null) {
                            player.reload()
                        }
                    }
                }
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
    suspend fun step(state: PlayerState) = lock.withLock { stepLocked(state.current?.track?.id, state.positionMs, state.durationMs) }

    /** As [step], for the open video. */
    suspend fun step(state: VideoState) = lock.withLock { stepLocked(state.item?.id, state.positionMs, state.durationMs) }

    private fun stepLocked(id: MediaId?, positionMs: Long, durationMs: Long?) {
        current = id
        // Looked up each time: a fallback or a finished download changes the source mid-track.
        val found = id?.let { current -> (sources.playable(current) as? Playable.Stream)?.let { Pending(current, it) } }
        // Once its file is cached the player still reads the item through the engine, so its torrent stays.
        val now = found ?: playing?.takeIf { it.id == id }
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
            _isStreaming.value = now != null
        }
        if (now != null) streaming.reportPosition(positionMs, durationMs)
    }

    /**
     * The playing stream and its torrent, once the player has waited for data for [STALL_MS]
     * or failed to read it. Each torrent counts once per track.
     */
    suspend fun stalled(state: PlayerState): Pair<MediaId, String>? = lock.withLock { stalledLocked(state.buffering, state.error != null) }

    /** As [stalled], for the open video. */
    suspend fun stalled(state: VideoState): Pair<MediaId, String>? = lock.withLock { stalledLocked(state.buffering, state.error != null) }

    private fun stalledLocked(buffering: Boolean, failed: Boolean): Pair<MediaId, String>? {
        val p = playing
        if (p == null || (!buffering && !failed)) {
            waitingSince = null
            return null
        }
        val since = waitingSince ?: now().also { waitingSince = it }
        if (!failed && now() - since < STALL_MS) return null
        waitingSince = null
        return (p.id to p.stream.infoHash).takeIf { stallsHandled.add(it) }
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

    /**
     * Downloads the start and end of [id]'s file behind what plays, so it starts at once when it
     * plays next; its torrent stays meanwhile. False when it doesn't stream or the engine refused.
     */
    suspend fun prefetch(id: MediaId): Boolean {
        val stream = sources.playable(id) as? Playable.Stream ?: return false
        val started = runCatching {
            sources.ensureAdded(stream.infoHash)
            streaming.prefetch(stream.infoHash, stream.file)
        }.isSuccess
        if (started) lock.withLock { prefetched = Pending(id, stream) }
        log(if (started) "Prefetching the start of $id" else "Couldn't prefetch $id")
        return started
    }

    /** Moves every streamed file that has finished into the cache. */
    suspend fun collect() = lock.withLock {
        val done = mutableListOf<MediaId>()
        var admitted = false
        for ((id, p) in pending) {
            if (sources.playable(id) != p.stream) {
                done += id
                continue
            }
            // Removed, as by Clear cache: the next play or fetch adds it again.
            val info = streaming.added(p.stream.infoHash)
            if (info == null) {
                done += id
                continue
            }
            val size = info.files.firstOrNull { it.index == p.stream.file }?.sizeBytes ?: continue
            val have = streaming.stats(p.stream.infoHash).fileBytes.getOrNull(p.stream.file) ?: continue
            val decile = if (size > 0) (have * 10 / size).toInt() else 10
            if (TmdbIds.isVideo(id) && decile > (deciles[id] ?: -1)) {
                deciles[id] = decile
                log("Downloading $id: ${decile * 10}% of ${size / (1024 * 1024)} MB")
            }
            if (have < size) continue
            val saved = streaming.savedFile(p.stream.infoHash, p.stream.file)
            if (saved == null) {
                // The engine copies the file out of its piece store first; say what it is doing, once per change.
                val state = runCatching { streaming.saveState(p.stream.infoHash, p.stream.file) }.getOrNull() ?: "waiting"
                val (last, since) = unsaved.getOrPut(id) { "" to now() }
                if (state != last) {
                    unsaved[id] = state to since
                    log("Downloaded $id; engine save: $state after ${(now() - since) / 1000} s")
                }
                continue
            }
            unsaved.remove(id)?.let { (_, since) -> log("Engine saved $id after ${(now() - since) / 1000} s") }
            admitted = cache.admit(id, saved) || admitted
            done += id
        }
        done.forEach {
            pending.remove(it)
            deciles.remove(it)
        }
        if (admitted) {
            // A show's next episode stays too: watching on is the likeliest next play.
            val next = setOfNotNull(current?.let(TmdbIds::nextEpisode), prefetched?.id)
            val keep = (pending.values + listOfNotNull(prefetched)).map { it.stream.infoHash }.toSet()
            cache.enforce(current, playing?.stream?.infoHash, keep, next)
        }
    }

    private companion object {
        const val TICK_MS = 1_000L
        const val CHECK_EVERY = 3
        const val AHEAD = 2
        const val AHEAD_EVERY_MS = 5_000L
        const val RETRY_MS = 2 * 60_000L
        const val STALL_MS = 20_000L
    }
}
