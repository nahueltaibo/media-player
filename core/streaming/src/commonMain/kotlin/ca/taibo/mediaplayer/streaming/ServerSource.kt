package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.model.MediaId

/** A file as the server keeps it, at a [url] that holds the user's token: never log it. */
data class ServerFile(val url: String, val name: String?, val sizeBytes: Long?) {
    override fun toString() = "ServerFile($name, $sizeBytes)"
}

/** The user's media server, as the source picker sees it. The calls that ask the server block. */
interface ServerSource {
    /** Whether [id] plays from the server now: it holds it and answered when last asked, or plays it already. */
    fun holds(id: MediaId): Boolean

    /** Whether a player has [id] open from the server: nothing else may take over, even while the server is away. */
    fun keeps(id: MediaId): Boolean

    /** As [holds], asking the server first; false within seconds when it can't be reached. */
    suspend fun answers(id: MediaId): Boolean

    /** The URL a player opens for [id], made for this device and its network; null when the server can't play it now. */
    fun open(id: MediaId): String?

    /** [id]'s file unchanged, for a cast device or to match subtitles; null when the server doesn't answer. */
    fun original(id: MediaId): ServerFile?
}
