package ca.taibo.mediaplayer.cast

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

class HttpReply(val status: Int, val headers: Map<String, String>, val body: String)

/**
 * A small HTTP/1.1 client for devices on the local network, which speak plain HTTP. It refuses
 * any address outside the LAN, so a device's description can't send it to the internet.
 */
object LanHttp {
    private const val TIMEOUT_MS = 5_000
    private const val MAX_BODY = 256 * 1024

    fun request(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null): HttpReply {
        val uri = URI(url)
        if (uri.scheme != "http") throw IOException("only plain HTTP devices are supported")
        val address = InetAddress.getByName(uri.host)
        if (!LanMediaServer.isPrivate(address)) throw IOException("the device isn't on the local network")
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val payload = body?.toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(address, port), TIMEOUT_MS)
            socket.soTimeout = TIMEOUT_MS
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: ${uri.host}:$port\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                if (payload != null) append("Content-Length: ${payload.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            payload?.let(out::write)
            out.flush()
            return read(socket.getInputStream())
        }
    }

    internal fun read(input: InputStream): HttpReply {
        val status = line(input)?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: throw IOException("not an HTTP reply")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val h = line(input) ?: break
            if (h.isEmpty()) break
            val colon = h.indexOf(':')
            if (colon > 0) headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
        }
        val bytes = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> chunked(input)
            headers["content-length"] != null -> {
                val length = headers["content-length"]!!.toLongOrNull() ?: throw IOException("bad length")
                if (length > MAX_BODY) throw IOException("reply too large")
                exactly(input, length.toInt())
            }
            else -> capped(input)
        }
        return HttpReply(status, headers, bytes.toString(Charsets.UTF_8))
    }

    private fun chunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = line(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: throw IOException("bad chunk")
            if (size == 0) break
            if (out.size() + size > MAX_BODY) throw IOException("reply too large")
            out.write(exactly(input, size))
            line(input)
        }
        return out.toByteArray()
    }

    private fun capped(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > MAX_BODY) throw IOException("reply too large")
        }
    }

    // InputStream.readNBytes needs Android 13.
    private fun exactly(input: InputStream, n: Int): ByteArray {
        val bytes = ByteArray(n)
        var at = 0
        while (at < n) {
            val read = input.read(bytes, at, n - at)
            if (read < 0) throw IOException("reply cut short")
            at += read
        }
        return bytes
    }

    private fun line(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8 * 1024) throw IOException("line too long")
            sb.append(b.toChar())
        }
    }
}

/** Just enough XML for UPnP descriptions and SOAP replies, without entity expansion. */
object Xml {
    /** The text of the first element named [tag], ignoring namespace prefixes. */
    fun text(xml: String, tag: String): String? = blocks(xml, tag).firstOrNull()?.let(::unescape)?.trim()

    /** The inner XML of every element named [tag]. */
    fun blocks(xml: String, tag: String): List<String> =
        Regex("<(?:[\\w.-]+:)?${Regex.escape(tag)}(?:\\s[^>]*)?>(.*?)</(?:[\\w.-]+:)?${Regex.escape(tag)}\\s*>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()

    fun escape(text: String): String = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    fun unescape(text: String): String = Regex("&(#x[0-9a-fA-F]+|#\\d+|lt|gt|amp|quot|apos);").replace(text) { m ->
        when (val e = m.groupValues[1]) {
            "lt" -> "<"
            "gt" -> ">"
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val code = if (e.startsWith("#x")) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) } ?: ""
            }
        }
    }
}
