package ca.taibo.mediaplayer.model

/** Where a playable item's bytes come from, in the order the player prefers them. */
sealed interface MediaSource {
    /** A file in a folder the user picked. Never evicted or moved by the app. */
    data class UserFile(val path: String) : MediaSource

    /** A complete file in the app's cache, subject to the size limit. */
    data class CachedFile(val path: String) : MediaSource

    /** One file of a torrent, streamed through the engine until it completes. */
    data class TorrentFile(val infoHash: String, val fileIndex: Int) : MediaSource

    /** A direct HTTP download, such as a podcast episode's enclosure. */
    data class Remote(val url: String) : MediaSource
}
