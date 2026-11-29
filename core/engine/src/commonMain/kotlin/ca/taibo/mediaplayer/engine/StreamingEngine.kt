package ca.taibo.mediaplayer.engine

/**
 * The Rust streaming engine as the app uses it. The rest of the app depends on this interface,
 * never on the generated bindings, so tests can swap in a fake.
 */
interface StreamingEngine {
    /** The engine version the native library was built from. */
    val version: String

    /** Checks a magnet or `.torrent` link with the rules the engine applies when adding one. */
    fun checkLink(link: String): LinkCheck
}

sealed interface LinkCheck {
    data class Magnet(val infoHash: String?) : LinkCheck

    data object TorrentUrl : LinkCheck

    data class Refused(val reason: String) : LinkCheck
}

/**
 * Loads the native engine. Fails with [EngineUnavailableException] when the library for this
 * platform is missing or doesn't load.
 */
expect fun loadStreamingEngine(): StreamingEngine

class EngineUnavailableException(cause: Throwable) : Exception("The streaming engine didn't load", cause)
