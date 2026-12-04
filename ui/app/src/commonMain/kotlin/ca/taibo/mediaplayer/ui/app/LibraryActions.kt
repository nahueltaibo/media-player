package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The library writes a tap makes. Each runs off the main thread on the app's scope, so it
 * finishes even when the screen that asked closes first.
 */
class LibraryActions(
    private val library: MediaLibrary,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    fun setLiked(id: MediaId, liked: Boolean): Job = write { library.setLiked(id, liked, now()) }

    fun setPlayed(ids: List<MediaId>, played: Boolean): Job = write { ids.forEach { library.setPlayed(it, played, now()) } }

    /** Makes a playlist named [name], trimmed, holding [items]. */
    fun createPlaylist(name: String, items: List<MediaId> = emptyList()): Job = write {
        val id = library.createPlaylist(name.trim(), now())
        if (items.isNotEmpty()) library.addToPlaylist(id, items)
    }

    fun addToPlaylist(id: Long, items: List<MediaId>): Job = write { library.addToPlaylist(id, items) }

    fun deletePlaylist(id: Long): Job = write { library.deletePlaylist(id) }

    fun removeFolder(uri: String): Job = write { library.removeFolder(uri) }

    private fun write(block: () -> Unit): Job = scope.launch(dispatcher) { block() }
}
