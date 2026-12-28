package ca.taibo.mediaplayer.playback

/** What a player asks about a video that plays from the user's own server. */
interface ServerStream {
    /** Whether [url] is one a video plays from the server with. */
    fun serves(url: String): Boolean

    /**
     * The audio tracks to choose from when the server converts the video at [url]: it sends only the
     * selected one. Empty when the file comes unchanged, as the player then finds them in it.
     */
    fun audio(url: String): List<MediaTrackOption>

    /** The URL that plays the video at [url] with the audio track [id] instead. Blocks; null when the server didn't manage it. */
    fun withAudio(url: String, id: String): String?
}
