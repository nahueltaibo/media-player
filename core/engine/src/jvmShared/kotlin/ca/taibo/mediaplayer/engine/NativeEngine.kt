package ca.taibo.mediaplayer.engine

import ca.taibo.mediaplayer.engine.ffi.LinkException
import ca.taibo.mediaplayer.engine.ffi.SourceKind
import ca.taibo.mediaplayer.engine.ffi.engineVersion
import ca.taibo.mediaplayer.engine.ffi.parseLink

private class NativeEngine : StreamingEngine {
    override val version: String = engineVersion()

    override fun checkLink(link: String): LinkCheck = try {
        val info = parseLink(link)
        when (info.kind) {
            SourceKind.MAGNET -> LinkCheck.Magnet(info.infoHash)
            SourceKind.TORRENT_URL -> LinkCheck.TorrentUrl
        }
    } catch (e: LinkException.Refused) {
        LinkCheck.Refused(e.reason)
    }
}

// JNA throws UnsatisfiedLinkError, an Error, when the library is missing.
actual fun loadStreamingEngine(): StreamingEngine = try {
    NativeEngine()
} catch (e: Throwable) {
    throw EngineUnavailableException(e)
}
