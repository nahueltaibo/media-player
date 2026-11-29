package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.Song

/**
 * Where a queue was started from, shown as "Playing from". A non-null [key]
 * names something the app can reopen, and is kept in play history.
 */
data class PlayContext(val title: String, val key: String? = null) {
    companion object {
        fun playlist(id: Long, name: String) = PlayContext(name, "playlist:$id")
        fun artist(pluginId: String, id: String, name: String) = PlayContext(name, "artist:$pluginId:$id")
        fun album(pluginId: String, id: String, title: String) = PlayContext(title, "album:$pluginId:$id")
        fun folder(uri: String, label: String) = PlayContext(label, "folder:$uri")
        val Liked = PlayContext("Liked songs", "liked")
        val Downloaded = PlayContext("Downloaded", "downloaded")
    }
}

/** Something recently played: a song on its own, or what a play started from. */
sealed interface RecentItem {
    data class Played(val song: Song) : RecentItem
    data class From(val context: PlayContext, val lastSong: Song?) : RecentItem
}

data class PlayedSong(val song: Song, val plays: Long)
