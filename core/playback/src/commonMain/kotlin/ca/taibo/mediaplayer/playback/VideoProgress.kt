package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves where a video is: every [everyMs] while it plays, when it pauses or ends, and when it
 * closes or another starts. It records one play once the profile's "played" mark is passed.
 */
class VideoProgress(private val library: ProgressStore, private val now: () -> Long, private val everyMs: Long = 10_000) {
    private var last: VideoState? = null
    private var savedAt = 0L
    private var counted: MediaId? = null

    /** Feeds one state; returns what it saved, if anything. */
    fun onState(state: VideoState): PlaybackProgress? {
        val previous = last
        last = state
        val item = state.item
        if (previous?.item != null && previous.item.id != item?.id) {
            save(previous)
        }
        if (item == null) return null
        if (previous?.item?.id != item.id) {
            savedAt = now()
            counted = null
            return null
        }
        val duration = state.durationMs ?: item.durationMs
        if (counted != item.id && item.profile.isPlayed(state.positionMs, duration)) {
            counted = item.id
            runCatching { library.recordPlay(item.id, now()) }
        }
        val paused = previous.playing && !state.playing
        val due = state.playing && now() - savedAt >= everyMs
        return if (paused || due || (state.ended && !previous.ended)) save(state) else null
    }

    private fun save(state: VideoState): PlaybackProgress? {
        val item = state.item ?: return null
        val duration = state.durationMs ?: item.durationMs
        val played = state.ended || item.profile.isPlayed(state.positionMs, duration)
        // Before the player reports a position, a save would wipe the spot it is resuming from.
        if (!played && state.positionMs < MIN_SAVED_MS) return null
        savedAt = now()
        val progress = PlaybackProgress(if (played) 0 else state.positionMs, duration, played, now())
        // A full disk fails the write; losing one save beats closing the video.
        return progress.takeIf { runCatching { library.saveProgress(item.id, it) }.isSuccess }
    }

    fun follow(playback: VideoPlayback, scope: CoroutineScope): Job = scope.launch {
        playback.state.collect { withContext(Dispatchers.Default) { onState(it) } }
    }

    companion object {
        private const val MIN_SAVED_MS = 1_000L

        /** Where to offer resuming [progress]: null when it was finished or barely started. */
        fun resumePoint(progress: PlaybackProgress?): Long? =
            progress?.takeIf { !it.played && it.positionMs >= MIN_SAVED_MS }?.positionMs
    }
}
