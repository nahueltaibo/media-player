package ca.taibo.mediaplayer.video

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

private const val CHUNK = 64 * 1024

/** The size and first and last 64 KiB of what [channel] reads; null for a file under 64 KiB. */
fun sampleChannel(channel: FileChannel): FileSample? {
    val size = channel.size()
    if (size < CHUNK) return null
    fun read(at: Long): ByteArray {
        val buffer = ByteBuffer.allocate(CHUNK)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, at + buffer.position()) < 0) error("The file ended early.")
        }
        return buffer.array()
    }
    return FileSample(size, read(0), read(size - CHUNK))
}

/** [sampleChannel] for a plain file path. */
fun sampleFile(path: String): FileSample? =
    File(path).takeIf { it.isFile }?.let { file -> RandomAccessFile(file, "r").use { sampleChannel(it.channel) } }

/** How long a range of a torrent stream may take; its last piece may still be on its way. */
private const val STREAM_TIMEOUT_MS = 20_000

/**
 * [sampleUrl] for a loopback stream URL or, when [onServer] says it is one, a file on the server the
 * user signed in to; [local] for anything else. No other remote address is read.
 */
fun sampleSource(uri: String, onServer: Boolean = false, local: (String) -> FileSample?): FileSample? =
    if (onServer || uri.startsWith("http://127.0.0.1:") || uri.startsWith("http://localhost:")) sampleUrl(uri) else local(uri)

/**
 * The size and first and last 64 KiB of a stream served with byte ranges, such as a torrent's
 * loopback URL; null for one under 64 KiB or a server that ignores ranges.
 */
fun sampleUrl(url: String): FileSample? {
    fun range(spec: String): Pair<ByteArray, Long>? {
        val conn = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
        try {
            conn.connectTimeout = STREAM_TIMEOUT_MS
            conn.readTimeout = STREAM_TIMEOUT_MS
            conn.setRequestProperty("Range", "bytes=$spec")
            if (conn.responseCode != 206) return null
            val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArray(CHUNK)
                var at = 0
                while (at < CHUNK) {
                    val n = input.read(out, at, CHUNK - at)
                    if (n < 0) break
                    at += n
                }
                if (at < CHUNK) return null
                out
            }
            return bytes to total
        } finally {
            conn.disconnect()
        }
    }
    val (head, size) = range("0-${CHUNK - 1}") ?: return null
    if (size < CHUNK) return null
    val (tail, _) = range("${size - CHUNK}-${size - 1}") ?: return null
    return FileSample(size, head, tail)
}
