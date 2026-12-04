package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.PlaybackProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves where a podcast episode or book is: every [everyMs] while it plays, when it pauses or
 * ends, and when another item replaces it. Plays are [PlayHistory]'s to count, so this only
 * saves progress. Music isn't followed. A book's progress is the book's, across its parts, so
 * going on to the next part isn't a change of item.
 */
class ListenProgress(private val library: MediaLibrary, private val now: () -> Long, private val everyMs: Long = 10_000) {
    private var last: PlayerState? = null
    private var savedAt = 0L
    // When the current item started being followed: a "played" mark made after it wins over its position.
    private var startedAt = 0L
    // A new start that hasn't reported its own position yet: it may still show 0 before seeking to where it resumes.
    private var settling = false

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

    private fun save(state: PlayerState, target: ListenTarget): PlaybackProgress? {
        val played = state.ended || target.profile.isPlayed(target.positionMs, target.durationMs)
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
        player.state.collect { withContext(Dispatchers.Default) { onState(it) } }
    }

    companion object {
        private const val MIN_SAVED_MS = 1_000L

        /**
         * Where [progress] resumes: a little before where it stopped, so a sentence isn't lost,
         * or the start once it was played.
         */
        fun startAt(progress: PlaybackProgress?, profile: PlaybackProfile): Long =
            if (progress == null || progress.played) 0 else (progress.positionMs - profile.rewindOnResumeMs).coerceAtLeast(0)
    }
}
