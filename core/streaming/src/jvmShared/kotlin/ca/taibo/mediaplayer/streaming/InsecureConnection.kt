package ca.taibo.mediaplayer.streaming

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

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
    if (source.upgraded && e !is InsecureConnectionException && isInsecureFailure(e)) throw InsecureConnectionException(e) else throw e
}

/**
 * Whether [error] is the https connection itself failing: refused, a failed TLS handshake, or
 * a redirect to http that cleartext rules block. Being offline (a name that didn't resolve, or a
 * network that can't be reached), a timeout or an HTTP error status isn't: those keep their own
 * messages.
 */
fun isInsecureFailure(error: Throwable): Boolean {
    val chain = generateSequence(error) { it.cause }.take(10).toList()
    if (chain.any { it is UnknownHostException || it is SocketTimeoutException || it is NoRouteToHostException }) return false
    // Offline with no route: "Network is unreachable" (ENETUNREACH) arrives as a ConnectException.
    if (chain.any { e -> UNREACHABLE.any { e.message?.contains(it, ignoreCase = true) == true } }) return false
    return chain.any {
        it is SSLException ||
            it is ConnectException ||
            it.javaClass.simpleName == "CleartextNotPermittedException" ||
            it.message?.contains("CLEARTEXT", ignoreCase = true) == true
    }
}

/** Whether [error] or one of its causes says an insecure connection is needed. */
fun needsInsecureConnection(error: Throwable?): Boolean =
    generateSequence(error) { it.cause }.take(10).any { it is InsecureConnectionException }

private val UNREACHABLE = listOf("unreachable", "ENETUNREACH", "EHOSTUNREACH", "ENETDOWN", "No route to host")
