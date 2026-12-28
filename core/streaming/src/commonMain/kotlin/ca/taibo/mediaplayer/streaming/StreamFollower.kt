package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.playback.Player
import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.withContext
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
    /**
     * Takes a finished download the user kept into their folders, in the background; false
     * leaves it to the cache. It must not block.
     */
    private val toFolder: ((MediaId, String) -> Boolean)? = null,
) {
    private data class Pending(val id: MediaId, val stream: PlaySource.Stream)

    private val lock = Mutex()
    private var playing: Pending? = null
    private var prefetched: Pending? = null

    // What played when [prefetched] was asked for: anything else opening ends the prefetch.
    private var prefetchedFor: MediaId? = null

    // What plays, streamed or from a file: eviction must never delete it mid-play.
    @Volatile
    private var current: MediaId? = null

    /** What plays now, streamed or from a file. */
    fun playingItem(): MediaId? = current

    private val pending = linkedMapOf<MediaId, Pending>()
    private val failedAt = mutableMapOf<MediaId, Long>()
    private var waitingSince: Long? = null

    // The length the player reported as the stream changed: still the last file's until the new one loads.
    private var lengthAtSwitch: Long? = null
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
    suspend fun step(state: PlayerState) = lock.withLock { stepLocked(state.current?.item?.id, state.positionMs, state.durationMs) }

    /** As [step], for the open video. */
    suspend fun step(state: VideoState) = lock.withLock { stepLocked(state.item?.id, state.positionMs, state.durationMs) }

    private fun stepLocked(id: MediaId?, positionMs: Long, durationMs: Long?) {
        current = id
        prefetched?.let { p ->
            // Playing it takes over: its full download follows below.
            if (p.id == id) clearPrefetch(stop = false) else if (id != prefetchedFor) clearPrefetch(stop = true)
        }
        // Looked up each time: a fallback or a finished download changes the source mid-track.
        val found = id?.let { current -> (sources.playable(current) as? PlaySource.Stream)?.let { Pending(current, it) } }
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
            lengthAtSwitch = durationMs
            _isStreaming.value = now != null
        }
        if (now != null) streaming.reportPosition(positionMs, durationMs)
    }

    /**
     * The playing stream and its torrent, once the player has waited for data for [STALL_MS]
     * or failed to read it. Each torrent counts once per track.
     */
    suspend fun stalled(state: PlayerState): Pair<MediaId, String>? = lock.withLock { stalledLocked(state.buffering, state.error != null) }

    /**
     * As [stalled], for the open video. A stream far shorter than the runtime the catalog gives,
     * as a trailer or a sample posted under the movie's name, counts as failed too.
     */
    suspend fun stalled(state: VideoState): Pair<MediaId, String>? = lock.withLock {
        stalledLocked(state.buffering, state.error != null || tooShort(state))
    }

    private fun tooShort(state: VideoState): Boolean {
        val p = playing ?: return false
        val item = state.item?.takeIf { it.id == p.id } ?: return false
        if (state.durationMs == lengthAtSwitch) return false
        return isTooShort(state.durationMs, item.durationMs)
    }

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
        state.upNext.take(AHEAD).forEach { fetch(it.item.id) }
    }

    /**
     * Downloads [id] in full in the background, so it reaches the cache. False when it doesn't
     * stream or its torrent didn't answer; that is retried only after [RETRY_MS].
     */
    suspend fun fetch(id: MediaId): Boolean {
        if (lock.withLock { id in pending }) return true
        // The server's copy plays, but a download comes from the torrent.
        val stream = sources.playable(id, fromServer = false) as? PlaySource.Stream ?: return false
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
     * plays next. Its torrent stays until [id] plays, something else opens or [releasePrefetch].
     * False when it doesn't stream or the engine refused.
     */
    suspend fun prefetch(id: MediaId): Boolean {
        val stream = try {
            val stream = sources.playable(id) as? PlaySource.Stream ?: return false
            sources.ensureAdded(stream.infoHash)
            streaming.prefetch(stream.infoHash, stream.file)
            stream
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Couldn't prefetch $id: ${e.message}")
            return false
        }
        // The engine has started: forgetting it now would leave its torrent unprotected.
        withContext(NonCancellable) {
            lock.withLock {
                if (prefetched?.id != id) clearPrefetch(stop = true)
                prefetched = Pending(id, stream)
                prefetchedFor = current
            }
        }
        log("Prefetching the start of $id")
        return true
    }

    /**
     * Stops streaming and downloading [ids], as when the user deletes them, so nothing moves them
     * into the cache again. A torrent they share with other items stays added.
     */
    suspend fun cancel(ids: Set<MediaId>) = lock.withLock {
        for (id in ids) {
            pending.remove(id)
            deciles.remove(id)
            unsaved.remove(id)
            failedAt.remove(id)
        }
        prefetched?.let { if (it.id in ids) clearPrefetch(stop = true) }
        playing?.let { p ->
            if (p.id in ids) {
                runCatching { streaming.stopPlayback() }
                playing = null
                _isStreaming.value = false
            }
        }
    }

    /** Ends a [prefetch], as when the player closes before the next item plays. */
    suspend fun releasePrefetch() = lock.withLock { clearPrefetch(stop = true) }

    private fun clearPrefetch(stop: Boolean) {
        val p = prefetched ?: return
        prefetched = null
        prefetchedFor = null
        // A full download of the same file must go on.
        if (stop && p.id !in pending) runCatching { streaming.stopPrefetch(p.stream.infoHash, p.stream.file) }
    }

    /** Moves every streamed file that has finished into the cache. */
    suspend fun collect() = lock.withLock {
        // Cached or moved to another torrent: nothing is left to prefetch.
        prefetched?.let { p -> if (sources.playable(p.id) != p.stream) clearPrefetch(stop = true) }
        val done = mutableListOf<MediaId>()
        var admitted = false
        for ((id, p) in pending) {
            if (sources.playable(id, fromServer = false) != p.stream) {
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
            if (toFolder?.invoke(id, saved) != true) admitted = cache.admit(id, saved) || admitted
            done += id
        }
        done.forEach {
            pending.remove(it)
            deciles.remove(it)
        }
        if (admitted) enforceLocked()
    }

    /**
     * Keeps the cache under its limit as [collect] does, sparing what plays, what downloads for
     * the queue and what is about to play: for files that arrive another way, such as episodes.
     */
    suspend fun enforceCache() = lock.withLock { enforceLocked() }

    private fun enforceLocked() {
        // A show's next episode stays too: watching on is the likeliest next play.
        val next = setOfNotNull(current?.let(TmdbIds::nextEpisode), prefetched?.id)
        val keep = (pending.values + listOfNotNull(prefetched)).map { it.stream.infoHash }.toSet()
        cache.enforce(current, playing?.stream?.infoHash, keep, next)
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

/**
 * Whether a video the player measured at [measuredMs] is far shorter than the [expectedMs] the
 * catalog gives: under half of a runtime of at least 20 minutes. Short films and unknown
 * lengths never count.
 */
fun isTooShort(measuredMs: Long?, expectedMs: Long?): Boolean {
    if (measuredMs == null || measuredMs <= 0 || expectedMs == null || expectedMs < 20 * 60_000L) return false
    return measuredMs * 2 < expectedMs
}
