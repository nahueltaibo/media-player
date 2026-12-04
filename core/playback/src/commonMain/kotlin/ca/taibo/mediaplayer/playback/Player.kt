package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.StateFlow

enum class RepeatMode { Off, All, One }

/** One queued item. [key] tells two copies of the same item apart. */
data class QueueEntry(val key: Long, val item: Playable) {
    /** The item when it's music, which is all casting and the saved queue handle. */
    val track: Track? get() = item as? Track
}

/**
 * What the player is doing. [queue] is in playing order: shuffled when [shuffle] is on.
 * [index] points into it, or is -1 when nothing is queued.
 */
data class PlayerState(
    val queue: List<QueueEntry> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.Off,
    val error: String? = null,
    /** Waiting for data while it should be playing. */
    val buffering: Boolean = false,
    /** Playback speed, 1 for normal. Music always plays at 1. */
    val speed: Float = 1f,
    /** Silent stretches are skipped, for spoken items where the player supports it. */
    val skipSilence: Boolean = false,
    /** The current item played to its end and playback stopped there. */
    val ended: Boolean = false,
) {
    val current: QueueEntry? get() = queue.getOrNull(index)

    /** The queued book's parts in order, when the whole queue is one book's parts. */
    val bookParts: List<BookPart>? =
        queue.takeIf { q -> q.isNotEmpty() && q.all { it.item is BookPart } }?.map { it.item as BookPart }

    /**
     * Where playback is across the whole book, when a book is queued: earlier parts count their
     * scanned length. Derived here, so no player has to report it.
     */
    val bookPositionMs: Long? = bookParts?.takeIf { index >= 0 }?.let { parts ->
        parts.take(index).sumOf { it.durationMs ?: 0 } + positionMs
    }

    /** The whole book's length, with the current part's as the player measures it when known. */
    val bookDurationMs: Long? = bookParts?.takeIf { index >= 0 }?.let { parts ->
        parts.withIndex().sumOf { (i, p) -> (if (i == index) durationMs ?: p.durationMs else p.durationMs) ?: 0 }
    }

    /** A book is queued, rather than music. */
    val spoken: Boolean get() = current?.let { it.track == null } ?: false

    /** What plays after the current track, in order. */
    val upNext: List<QueueEntry> get() = if (index < 0) queue else queue.drop(index + 1)

    /**
     * What another player needs to carry on from here, or null when nothing is queued. A spoken
     * queue gives none, so casting and the saved queue only ever see music.
     */
    fun snapshot(): QueueSnapshot? {
        if (current == null) return null
        val tracks = queue.map { it.track ?: return null }
        return QueueSnapshot(tracks, index, positionMs, shuffle, repeat, playing)
    }
}

/**
 * A queue handed from one player to another, as when casting starts or ends. [tracks] is in
 * playing order, so a shuffled queue keeps what plays next.
 */
data class QueueSnapshot(
    val tracks: List<Track>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val playing: Boolean,
)

/** Plays tracks. The Android app backs it with a Media3 service; elsewhere it may be unavailable. */
interface Player {
    val state: StateFlow<PlayerState>

    /** False where this build can't play yet; the UI then explains instead of failing. */
    val available: Boolean

    /** Replaces the queue with [tracks] and plays from [start]. */
    fun playAll(tracks: List<Track>, start: Int = 0, shuffle: Boolean = false)

    /** Loads a saved queue paused at [positionMs], when nothing is queued yet. */
    fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode)

    fun playPause()

    fun next()

    /** Restarts the track if it's past its first seconds, else goes to the previous one. */
    fun previous()

    fun seekTo(positionMs: Long)

    /** Jumps to [entry] in the queue. */
    fun skipTo(entry: QueueEntry)

    fun setShuffle(on: Boolean)

    fun setRepeat(mode: RepeatMode)

    /** Puts [tracks] right after the current one. */
    fun playNext(tracks: List<Track>)

    fun addToQueue(tracks: List<Track>)

    /** Moves [entry] to queue position [to]. Does nothing while shuffling. */
    fun move(entry: QueueEntry, to: Int)

    fun remove(entry: QueueEntry)

    /** Opens the current track again at the same position, after its source changed. */
    fun reload()

    /** Replaces the queue with [snapshot], at its position, playing only when [play]. */
    fun take(snapshot: QueueSnapshot, play: Boolean)

    /** Stops and lets go of the current track, keeping nothing queued. */
    fun stop()

    /**
     * Replaces the queue with one spoken [item], such as a book, playing from
     * [startMs] at [speed]. Shuffle turns off and repeat to [RepeatMode.Off]; playback stops
     * when it ends.
     */
    fun play(item: Playable, startMs: Long, speed: Float)

    /**
     * Replaces the queue with a book's [parts], in order, and plays from [startMs] across the
     * whole book at [speed]: the part holding that position, at the right offset. Shuffle and
     * repeat turn off, and playback stops after the last part.
     */
    fun playParts(parts: List<BookPart>, startMs: Long, speed: Float)

    /**
     * Moves to [positionMs] in queued [entry] as one step, keeping play or pause. Two steps would
     * race: [skipTo] always plays and starts at 0.
     */
    fun seekToEntry(entry: QueueEntry, positionMs: Long)

    /**
     * Gives queued book part [id] the length [durationMs] the player measured, over the estimate
     * it was queued with, so positions across the book count it from now on. The part keeps
     * playing where it is.
     */
    fun updatePartDuration(id: MediaId, durationMs: Long)

    /** Pauses when the current item ends instead of going on to the next, until turned off. */
    fun pauseAtEndOfItem(on: Boolean)

    /**
     * Moves [deltaMs] from where the player is now, forward or back, within the item, or across
     * parts when a book is queued.
     */
    fun skip(deltaMs: Long)

    /** Sets the speed of what plays. Ignored where [speedSupported] is false. */
    fun setSpeed(speed: Float)

    /** Skips silent stretches. Ignored where [skipSilenceSupported] is false. */
    fun setSkipSilence(on: Boolean)

    /** Whether [setSpeed] works here; the UI hides the speed control otherwise. */
    val speedSupported: Boolean

    /** Whether [setSkipSilence] works here. */
    val skipSilenceSupported: Boolean
}

/** [entries] with book part [id]'s length set to [durationMs]; anything else stays as it is. */
fun withPartDuration(entries: List<QueueEntry>, id: MediaId, durationMs: Long): List<QueueEntry> = entries.map { e ->
    val part = e.item as? BookPart
    if (part != null && part.id == id) e.copy(item = part.copy(durationMs = durationMs)) else e
}

/**
 * Where [deltaMs] from [positionMs] into part [part] of [parts] lands, across part boundaries,
 * clamped to the book. Every player's cross-part skip goes through it, from its own exact position.
 */
fun skipInBook(parts: List<BookPart>, part: Int, positionMs: Long, deltaMs: Long): PartPosition {
    val timeline = BookTimeline(parts.map { it.durationMs ?: 0 }, emptyList())
    return timeline.locate(timeline.bookPosition(part, positionMs) + deltaMs)
}

/** For builds without playback yet: keeps no queue and says so. */
class UnavailablePlayer : Player {
    override val state: StateFlow<PlayerState> = kotlinx.coroutines.flow.MutableStateFlow(PlayerState())
    override val available = false
    override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) = Unit
    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) = Unit
    override fun playPause() = Unit
    override fun next() = Unit
    override fun previous() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun skipTo(entry: QueueEntry) = Unit
    override fun setShuffle(on: Boolean) = Unit
    override fun setRepeat(mode: RepeatMode) = Unit
    override fun playNext(tracks: List<Track>) = Unit
    override fun addToQueue(tracks: List<Track>) = Unit
    override fun move(entry: QueueEntry, to: Int) = Unit
    override fun remove(entry: QueueEntry) = Unit
    override fun reload() = Unit
    override fun take(snapshot: QueueSnapshot, play: Boolean) = Unit
    override fun stop() = Unit
    override fun play(item: Playable, startMs: Long, speed: Float) = Unit
    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) = Unit
    override fun seekToEntry(entry: QueueEntry, positionMs: Long) = Unit
    override fun updatePartDuration(id: MediaId, durationMs: Long) = Unit
    override fun pauseAtEndOfItem(on: Boolean) = Unit
    override fun skip(deltaMs: Long) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSkipSilence(on: Boolean) = Unit
    override val speedSupported = false
    override val skipSilenceSupported = false
}
