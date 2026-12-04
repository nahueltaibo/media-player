package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.PlaybackProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Saves where a book is: every [everyMs] while it plays, when it pauses or
 * ends, and when another item replaces it. Plays are [PlayHistory]'s to count, so this only
 * saves progress. Music isn't followed. A book's progress is the book's, across its parts, so
 * going on to the next part isn't a change of item.
 *
 * A book found in a torrent starts with estimated part lengths. As each part plays, the length the
 * player measures replaces the estimate, in the library and in the player's queue. Until then its
 * total is only an estimate, so such a book counts as played only at the end of its last part.
 */
class ListenProgress(private val library: ProgressStore, private val now: () -> Long, private val everyMs: Long = 10_000) {
    private var last: PlayerState? = null
    private var savedAt = 0L
    // When the current item started being followed: a "played" mark made after it wins over its position.
    private var startedAt = 0L
    // A new start that hasn't reported its own position yet: it may still show 0 before seeking to where it resumes.
    private var settling = false
    // The last part length written, so a player that applies it late, or never, doesn't cause a write each tick.
    private var written: Pair<MediaId, Long>? = null

    /** Feeds one state; returns what it saved, if anything. */
    fun onState(state: PlayerState): PlaybackProgress? {
        val previous = last
        last = state
        val target = state.spokenTarget()
        val before = previous?.spokenTarget()
        if (before != null && before.id != target?.id) save(previous, before)
        if (target == null) return null
        // A new item, a new queue for the same one, or playing it again after its end starts afresh.
        val restarted = previous?.queue?.map { it.key } != state.queue.map { it.key } || (previous.ended && !state.ended)
        if (before?.id != target.id || restarted) {
            savedAt = now()
            startedAt = now()
            settling = true
            return null
        }
        if (settling && (state.positionMs >= MIN_SAVED_MS || state.positionMs != previous.positionMs || state.index != previous.index)) {
            settling = false
        }
        val paused = previous.playing && !state.playing
        val due = state.playing && now() - savedAt >= everyMs
        return if (paused || due || (state.ended && !previous.ended)) save(state, target) else null
    }

    private fun PlayerState.spokenTarget(): ListenTarget? = if (spoken) listenTarget() else null

    /**
     * When the queued length of the playing part of a catalog book differs from the one the player
     * measured, saves the measured one, if the library doesn't hold it already, and returns the
     * part and its length for the player's queue. Null once the queue agrees, without asking the library.
     */
    fun measure(state: PlayerState): Pair<MediaId, Long>? {
        val part = state.current?.item as? BookPart ?: return null
        val measured = state.durationMs?.takeIf { it > 0 } ?: return null
        if (!isCatalog(part)) return null
        if (part.durationMs?.let { abs(it - measured) < SAME_LENGTH_MS } == true) return null
        // The library may have it already, as from a cached file's own length: the queue still needs it.
        val measuredPart = part.id to measured
        if (written != measuredPart) {
            library.setPartDuration(part.id, measured)
            written = measuredPart
        }
        return measuredPart
    }

    private fun isPlayed(state: PlayerState, target: ListenTarget): Boolean {
        val parts = state.bookParts
        if (parts == null || !isCatalog(parts.first())) return target.profile.isPlayed(target.positionMs, target.durationMs)
        // Estimated parts make the total uncertain: only the last part, by its own length, counts.
        if (state.index != parts.lastIndex) return false
        return target.profile.isPlayed(state.positionMs, state.durationMs ?: parts.last().durationMs)
    }

    private fun save(state: PlayerState, target: ListenTarget): PlaybackProgress? {
        val played = state.ended || isPlayed(state, target)
        // Before the player reports a position, a save would wipe the spot it is resuming from. A book
        // counts its place across the book, so a pause at a part's start still saves.
        if (!played && target.positionMs < MIN_SAVED_MS) return null
        // Nor before a new start reports where it is: a book opens the part at 0 before seeking into it.
        if (!played && settling && state.positionMs < MIN_SAVED_MS) return null
        // Marked played (Mark finished) while it was playing: the mark stays.
        if (!played && library.progress(target.id)?.let { it.played && it.updatedAtMs >= startedAt } == true) return null
        savedAt = now()
        return PlaybackProgress(if (played) 0 else target.positionMs, target.durationMs, played, now())
            .also { library.saveProgress(target.id, it) }
    }

    fun follow(player: Player, scope: CoroutineScope): Job = scope.launch {
        player.state.collect { state ->
            val measured = withContext(Dispatchers.Default) {
                onState(state)
                measure(state)
            }
            measured?.let { (id, ms) -> player.updatePartDuration(id, ms) }
        }
    }

    companion object {
        private const val MIN_SAVED_MS = 1_000L

        /** Lengths this close are the same file's: containers and decoders differ by a few frames. */
        private const val SAME_LENGTH_MS = 1_000L

        /** A part of a book found online, whose length may be an estimate until it plays. */
        private fun isCatalog(part: BookPart) = !part.bookId.value.startsWith("local:")

        /**
         * Where [progress] resumes: a little before where it stopped, so a sentence isn't lost,
         * or the start once it was played.
         */
        fun startAt(progress: PlaybackProgress?, profile: PlaybackProfile): Long =
            if (progress == null || progress.played) 0 else (progress.positionMs - profile.rewindOnResumeMs).coerceAtLeast(0)
    }
}
