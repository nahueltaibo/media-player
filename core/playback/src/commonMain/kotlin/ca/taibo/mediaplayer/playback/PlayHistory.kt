package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.model.BookPart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Records a play once the current entry passes its profile's "played" mark (half the track or
 * four minutes, for music), so skipped tracks don't count toward Recently and Most played. A
 * book's parts count as the book, by its place in the whole book: one play when it finishes.
 */
class PlayHistory(private val library: ProgressStore, private val now: () -> Long) {
    private var counted: Any? = null
    private var lastKey: Any? = null

    /** Feeds one state update; returns true when it recorded a play. */
    fun onState(state: PlayerState): Boolean {
        val entry = state.current ?: return false
        val target = state.listenTarget() ?: return false
        // A part change isn't a new item: the book is.
        val key: Any = if (entry.item is BookPart) target.id else entry.key
        if (key != lastKey) {
            lastKey = key
            counted = null
        }
        // A restart (repeat one, or seeking back to the start) lets the same entry count again.
        if (counted == key && target.positionMs < RESTART_MS) counted = null
        if (counted == key) return false
        if (!target.profile.isPlayed(target.positionMs, target.durationMs)) return false
        counted = key
        library.recordPlay(target.id, now())
        return true
    }

    fun follow(player: Player, scope: CoroutineScope): Job = scope.launch {
        player.state.collect { onState(it) }
    }

    private companion object {
        const val RESTART_MS = 2_000L
    }
}
