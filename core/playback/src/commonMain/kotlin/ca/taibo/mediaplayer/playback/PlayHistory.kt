package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.profile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Records a play once the current entry passes its profile's "played" mark (half the track or
 * four minutes, for music), so skipped tracks don't count toward Recently and Most played.
 */
class PlayHistory(private val library: MediaLibrary, private val now: () -> Long) {
    private var counted: Long? = null
    private var lastKey: Long? = null

    /** Feeds one state update; returns true when it recorded a play. */
    fun onState(state: PlayerState): Boolean {
        val entry = state.current ?: return false
        if (entry.key != lastKey) {
            lastKey = entry.key
            counted = null
        }
        // A restart (repeat one, or seeking back to the start) lets the same entry count again.
        if (counted == entry.key && state.positionMs < RESTART_MS) counted = null
        if (counted == entry.key) return false
        val duration = state.durationMs ?: entry.track.durationMs
        if (!entry.track.profile.isPlayed(state.positionMs, duration)) return false
        counted = entry.key
        library.recordPlay(entry.track.id, now())
        return true
    }

    fun follow(player: Player, scope: CoroutineScope): Job = scope.launch {
        player.state.collect { onState(it) }
    }

    private companion object {
        const val RESTART_MS = 2_000L
    }
}
