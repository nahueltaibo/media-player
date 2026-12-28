package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.MediaId

/**
 * A movie, show or episode the user's media server holds. [id] is its TMDB id, as streamed videos
 * use, and [serverId] the server's own. An episode's [title] is empty.
 */
data class ServerItem(
    val id: MediaId,
    val serverId: String,
    val title: String,
    val year: Int?,
    val posterUrl: String?,
    val addedAtMs: Long,
)

/** What the user's media server held when it was last asked. */
interface ServerStore {
    fun serverItems(): List<ServerItem>

    /** Replaces everything saved before with [items]. */
    fun saveServerItems(items: List<ServerItem>)
}

internal class SqlServer(rows: LibraryRows) : SqlStore(rows), ServerStore {
    override fun serverItems(): List<ServerItem> = server.serverItems().executeAsList().map {
        ServerItem(MediaId(it.id), it.server_id, it.title, it.year?.toInt(), it.poster_url, it.added_at)
    }

    override fun saveServerItems(items: List<ServerItem>) = db.transaction {
        server.clearServerItems()
        items.forEach {
            server.addServerItem(Server_item(it.id.value, it.serverId, it.title, it.year?.toLong(), it.posterUrl, it.addedAtMs))
        }
    }
}
