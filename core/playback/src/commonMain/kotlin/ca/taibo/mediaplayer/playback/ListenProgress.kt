package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves where a podcast episode or book is: every [everyMs] while it plays, when it pauses or
 * ends, and when another item replaces it. Plays are [PlayHistory]'s to count, so this only
 * saves progress. Music isn't followed.
 */
class ListenProgress(private val library: MediaLibrary, private val now: () -> Long, private val everyMs: Long = 10_000) {
    private var last: PlayerState? = null
    private var savedAt = 0L

    /** Feeds one state; returns what it saved, if anything. */
    fun onState(state: PlayerState): PlaybackProgress? {
        val previous = last
        last = state
        val item = state.spokenItem()
        val before = previous?.spokenItem()
        if (before != null && before.id != item?.id) save(previous, before)
        if (item == null) return null
        if (before?.id != item.id) {
            savedAt = now()
            return null
        }
        val paused = previous.playing && !state.playing
        val due = state.playing && now() - savedAt >= everyMs
        return if (paused || due || (state.ended && !previous.ended)) save(state, item) else null
    }

    private fun PlayerState.spokenItem(): Playable? = current?.item?.takeIf { spoken }

    private fun save(state: PlayerState, item: Playable): PlaybackProgress? {
        val duration = state.durationMs ?: item.durationMs
        val played = state.ended || item.profile.isPlayed(state.positionMs, duration)
        // Before the player reports a position, a save would wipe the spot it is resuming from.
        if (!played && state.positionMs < MIN_SAVED_MS) return null
        savedAt = now()
        return PlaybackProgress(if (played) 0 else state.positionMs, duration, played, now())
            .also { library.saveProgress(item.id, it) }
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
