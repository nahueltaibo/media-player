package ca.taibo.mediaplayer.cast

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** One response body for a byte range of a served item. */
class MediaResponse(
    val status: Int,
    val contentType: String,
    val contentLength: Long?,
    val contentRange: String?,
    val body: InputStream?,
)

/** Something the LAN server can send. [open] gets the raw `Range` header, or null. */
fun interface ServedMedia {
    fun open(range: String?): MediaResponse
}

/**
 * Serves media to cast devices over plain HTTP, only while started. It binds to one LAN
 * address, answers only paths carrying the session's random token, only from private
 * addresses, and supports `Range` requests, which devices use to seek. Replies allow any origin,
 * since a Cast receiver is a web page that fetches subtitles with scripts.
 */
class LanMediaServer(private val random: SecureRandom = SecureRandom()) {
    private val items = ConcurrentHashMap<String, ServedMedia>()
    private val ids = AtomicLong()
    private val slots = Semaphore(MAX_CONNECTIONS)

    @Volatile private var socket: ServerSocket? = null

    @Volatile private var token: ByteArray = ByteArray(0)

    val running: Boolean get() = socket != null

    /** Starts on [address], port chosen by the system, with a new token. Stops any earlier run. */
    @Synchronized
    fun start(address: InetAddress) {
        stop()
        token = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val server = ServerSocket()
        server.bind(InetSocketAddress(address, 0), BACKLOG)
        socket = server
        thread(name = "cast-server", isDaemon = true) { accept(server) }
    }

    /** Closes the socket and forgets every item, so no URL handed out works any more. */
    @Synchronized
    fun stop() {
        socket?.let { runCatching { it.close() } }
        socket = null
        items.clear()
        token = ByteArray(0)
    }

    /** The URL a device fetches [media] from. [extension] helps devices that judge by name. */
    fun publish(media: ServedMedia, extension: String?): String {
        val server = socket ?: throw IllegalStateException("the cast server isn't running")
        val id = ids.incrementAndGet().toString()
        items[id] = media
        val host = server.inetAddress.let { if (it is Inet6Address) "[${it.hostAddress?.substringBefore('%')}]" else it.hostAddress }
        val suffix = extension?.takeIf { it.matches(Regex("[a-z0-9]{1,5}")) }?.let { ".$it" } ?: ""
        return "http://$host:${server.localPort}/${encode(token)}/$id$suffix"
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                return
            }
            // One can still come through as the socket closes; nobody gets an answer after that.
            if (server.isClosed) {
                runCatching { client.close() }
                return
            }
            if (!slots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            thread(name = "cast-client", isDaemon = true) {
                try {
                    client.use(::serve)
                } catch (_: IOException) {
                    // The device closed the connection, as it does on every seek.
                } finally {
                    slots.release()
                }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val out = BufferedOutputStream(client.getOutputStream(), BUFFER)
        if (!isPrivate(client.inetAddress)) return reply(out, 403, head = false)
        val request = readRequest(client.getInputStream()) ?: return reply(out, 400, head = false)
        val head = request.method == "HEAD"
        if (request.method == "OPTIONS") return reply(out, 204, head = false)
        if (request.method != "GET" && !head) return reply(out, 405, head = false)
        val media = find(request.path) ?: return reply(out, 404, head)
        val response = try {
            media.open(request.headers["range"])
        } catch (e: IOException) {
            return reply(out, 502, head)
        }
        response.body.use { body ->
            out.writeHead(response.status, buildMap {
                put("Content-Type", response.contentType)
                put("Accept-Ranges", "bytes")
                response.contentLength?.let { put("Content-Length", it.toString()) }
                response.contentRange?.let { put("Content-Range", it) }
                // DLNA renderers want these before they'll stream or seek.
                put("transferMode.dlna.org", "Streaming")
                put("contentFeatures.dlna.org", "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000")
                putAll(CORS)
            })
            if (!head && body != null) body.copyTo(out, BUFFER)
            out.flush()
        }
    }

    private fun find(path: String): ServedMedia? {
        val parts = path.substringBefore('?').trimStart('/').split('/')
        if (parts.size != 2) return null
        val given = runCatching { Base64.getUrlDecoder().decode(parts[0]) }.getOrNull() ?: return null
        val expected = token
        if (expected.isEmpty() || !MessageDigest.isEqual(given, expected)) return null
        return items[parts[1].substringBefore('.')]
    }

    private fun reply(out: OutputStream, status: Int, head: Boolean) {
        out.writeHead(status, mapOf("Content-Length" to "0") + CORS)
        out.flush()
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): Request? {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        var total = 0
        while (true) {
            val b = input.read()
            if (b < 0 || ++total > MAX_HEAD) return null
            if (b == '\n'.code) {
                val text = line.toString().trimEnd('\r')
                if (text.isEmpty()) break
                lines += text
                line.clear()
            } else {
                line.append(b.toChar())
            }
        }
        val first = lines.firstOrNull()?.split(' ') ?: return null
        if (first.size != 3 || !first[2].startsWith("HTTP/1.")) return null
        val headers = lines.drop(1).mapNotNull { h ->
            val colon = h.indexOf(':').takeIf { it > 0 } ?: return@mapNotNull null
            h.substring(0, colon).trim().lowercase() to h.substring(colon + 1).trim()
        }.toMap()
        return Request(first[0], first[1], headers)
    }

    private fun OutputStream.writeHead(status: Int, headers: Map<String, String>) {
        val text = buildString {
            append("HTTP/1.1 $status ${reason(status)}\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        write(text.toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        private const val TOKEN_BYTES = 32
        private const val MAX_CONNECTIONS = 16
        private const val BACKLOG = 16
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_HEAD = 16 * 1024
        private const val BUFFER = 64 * 1024

        // Lets a receiver's page read text tracks and ranges; the token still guards every item.
        private val CORS = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to "Range, Content-Type",
            "Access-Control-Expose-Headers" to "Content-Length, Content-Range, Accept-Ranges",
        )

        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun reason(status: Int) = when (status) {
            200 -> "OK"
            204 -> "No Content"
            206 -> "Partial Content"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            416 -> "Range Not Satisfiable"
            502 -> "Bad Gateway"
            else -> "Status"
        }

        /** LAN, link-local and loopback addresses, IPv6 unique-local included. */
        fun isPrivate(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
            return address is Inet6Address && (address.address[0].toInt() and 0xFE) == 0xFC
        }

        /** The local address this device uses to reach [host], so the server binds only there. */
        fun localAddressFor(host: String): InetAddress {
            val target = InetAddress.getByName(host)
            require(isPrivate(target)) { "the device isn't on the local network" }
            val local = DatagramSocket().use { s ->
                s.connect(target, DISCARD_PORT)
                s.localAddress
            }
            if (local.isAnyLocalAddress) throw IOException("no network interface reaches the device")
            return local
        }

        private const val DISCARD_PORT = 9
    }
}

/** A byte range asked for in a `Range` header, resolved against the item's size. */
sealed interface ByteRange {
    data object Whole : ByteRange

    data class Part(val first: Long, val last: Long) : ByteRange {
        val length get() = last - first + 1
    }

    data object Unsatisfiable : ByteRange

    companion object {
        /**
         * Parses a single `bytes=` range. Several ranges or an unknown unit get the whole item,
         * which the HTTP spec allows a server to answer with.
         */
        fun parse(header: String?, size: Long): ByteRange {
            val spec = header?.trim()?.takeIf { it.startsWith("bytes=", ignoreCase = true) }?.substring(6)?.trim()
                ?: return Whole
            if (',' in spec) return Whole
            val dash = spec.indexOf('-').takeIf { it >= 0 } ?: return Whole
            val start = spec.substring(0, dash).trim()
            val end = spec.substring(dash + 1).trim()
            if (start.isEmpty()) {
                val suffix = end.toLongOrNull() ?: return Whole
                if (suffix <= 0 || size == 0L) return Unsatisfiable
                return Part((size - suffix).coerceAtLeast(0), size - 1)
            }
            val first = start.toLongOrNull()?.takeIf { it >= 0 } ?: return Whole
            if (first >= size) return Unsatisfiable
            val last = if (end.isEmpty()) size - 1 else (end.toLongOrNull() ?: return Whole)
            if (last < first) return Whole
            return Part(first, last.coerceAtMost(size - 1))
        }
    }
}
