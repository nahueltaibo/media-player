package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.SavedPosition
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves the queue as it changes and puts it back after the app restarts, paused where it was.
 * The items are rewritten only when the queue changes; the position at most every [everyMs].
 */
class QueueSaver(private val library: MediaLibrary, private val now: () -> Long, private val everyMs: Long = 5_000) {
    private var savedKeys: List<Long>? = null
    private var savedAt = 0L
    private var savedPlaying = false

    /** What to write for [state], if anything. Pure, so it can be tested without a player. */
    internal fun decide(state: PlayerState): Write? {
        // A spoken item resumes from its own progress, so a music queue saved before it must not
        // come back over it after the app restarts: it is cleared once, and nothing more is saved.
        if (state.spoken) {
            if (savedKeys?.isEmpty() == true) return null
            savedKeys = emptyList()
            savedAt = now()
            savedPlaying = state.playing
            return Write.Queue(emptyList(), SavedPosition(0, 0, false, RepeatMode.Off.name))
        }
        // An emptied queue clears what was saved; one that was never filled saves nothing.
        if (state.queue.isEmpty() && savedKeys.isNullOrEmpty()) return null
        val position = SavedPosition(state.index.coerceAtLeast(0), state.positionMs, state.shuffle, state.repeat.name)
        val keys = state.queue.map { it.key }
        val due = now() - savedAt >= everyMs || state.playing != savedPlaying
        return when {
            keys != savedKeys -> Write.Queue(state.queue.map { it.item.id }, position)
            due -> Write.Position(position)
            else -> null
        }.also {
            if (it != null) {
                savedKeys = keys
                savedAt = now()
                savedPlaying = state.playing
            }
        }
    }

    internal sealed interface Write {
        data class Queue(val items: List<MediaId>, val position: SavedPosition) : Write

        data class Position(val position: SavedPosition) : Write
    }

    /** Restores the saved queue into [player], then saves every change. */
    fun follow(player: Player, scope: CoroutineScope): Job = scope.launch {
        val saved = withContext(Dispatchers.Default) { library.savedQueue() }
        if (saved != null) {
            val p = saved.position
            val repeat = RepeatMode.entries.firstOrNull { it.name == p.repeat } ?: RepeatMode.Off
            player.restore(saved.tracks, p.index, p.positionMs, p.shuffle, repeat)
        }
        player.state.collect { state ->
            when (val write = decide(state)) {
                is Write.Queue -> withContext(Dispatchers.Default) { library.saveQueue(write.items, write.position) }
                is Write.Position -> withContext(Dispatchers.Default) { library.savePosition(write.position) }
                null -> Unit
            }
        }
    }
}
