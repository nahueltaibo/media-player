package ca.taibo.mediaplayer.streaming

import java.io.IOException

/** An enclosure's https address failed where the feed gave http: only cleartext might reach it. */
class InsecureConnectionException(cause: Throwable? = null) : IOException(PlaySource.INSECURE_MESSAGE, cause)

/**
 * Opens [source] through [open], which fetches an address the way a data source or downloader
 * does. When an address upgraded to https fails, the failure says the episode needs an
 * insecure connection, which the app doesn't allow.
 */
fun <T> openRemote(source: PlaySource.Remote, open: (String) -> T): T = try {
    open(source.uri())
} catch (e: IOException) {
    if (source.upgraded && e !is InsecureConnectionException) throw InsecureConnectionException(e) else throw e
}

/** Whether [error] or one of its causes says an insecure connection is needed. */
fun needsInsecureConnection(error: Throwable?): Boolean =
    generateSequence(error) { it.cause }.take(10).any { it is InsecureConnectionException }
