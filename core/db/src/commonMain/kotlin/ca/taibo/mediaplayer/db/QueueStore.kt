package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.map

/** The player's queue, kept across restarts. */
interface QueueStore {
    /** Replaces the saved queue. [items] is in playing order; [index] points into it. */
    fun saveQueue(items: List<MediaId>, position: SavedPosition)

    fun savePosition(position: SavedPosition)

    /** The saved queue, without items that left the library since. Null when nothing was saved. */
    fun savedQueue(): SavedQueue?
}

internal class SqlQueue(rows: LibraryRows) : SqlStore(rows), QueueStore {
    override fun saveQueue(items: List<MediaId>, position: SavedPosition): Unit = db.transaction {
        queue.clearQueue()
        items.forEachIndexed { i, id -> queue.insertQueueItem(i.toLong(), id.value) }
        savePosition(position)
    }

    override fun savePosition(position: SavedPosition) {
        queue.savePlayer(
            position.index.toLong(), position.positionMs, if (position.shuffle) 1 else 0, position.repeat,
        )
    }

    override fun savedQueue(): SavedQueue? = db.transactionWithResult {
        val player = queue.savedPlayer().executeAsOneOrNull() ?: return@transactionWithResult null
        val ids = queue.savedQueueIds().executeAsList()
        val tracks = queue.savedQueue().executeAsList().map { it.toItem() }.filterIsInstance<Track>()
        if (tracks.isEmpty()) return@transactionWithResult null
        // Removed tracks shift the queue, so find the saved current item among those left.
        val currentId = ids.getOrNull(player.current_position.toInt())
        val index = tracks.indexOfFirst { it.id.value == currentId }
        SavedQueue(
            tracks,
            SavedPosition(
                index = index.coerceAtLeast(0),
                positionMs = if (index >= 0) player.position_ms else 0,
                shuffle = player.shuffle != 0L,
                repeat = player.repeat_mode,
            ),
        )
    }
}
