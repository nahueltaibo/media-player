package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.Playable
import ca.taibo.mediaplayer.streaming.SourceResolver
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel

/** Serves byte ranges of something seekable whose size is known, such as a file. */
class SeekableMedia(
    private val mimeType: String,
    private val size: () -> Long,
    private val channel: () -> SeekableByteChannel,
) : ServedMedia {
    override fun open(range: String?): MediaResponse {
        val total = size()
        return when (val r = ByteRange.parse(range, total)) {
            ByteRange.Whole -> MediaResponse(200, mimeType, total, null, Channels.newInputStream(channel()))
            is ByteRange.Part -> {
                val ch = channel().position(r.first)
                MediaResponse(206, mimeType, r.length, "bytes ${r.first}-${r.last}/$total", Channels.newInputStream(ch).limited(r.length))
            }
            ByteRange.Unsatisfiable -> MediaResponse(416, mimeType, 0, "bytes */$total", null)
        }
    }

    companion object {
        fun file(file: File, mimeType: String) = SeekableMedia(mimeType, file::length) { RandomAccessFile(file, "r").channel }
    }
}

/**
 * Relays requests to the engine's loopback stream server, which already handles ranges and
 * waits for torrent pieces. Its URL holds the engine's token: it must not reach a device.
 */
class LoopbackMedia(private val url: String, private val fallbackType: String) : ServedMedia {
    override fun open(range: String?): MediaResponse {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        // A torrent may wait for peers before its first bytes.
        c.readTimeout = 60_000
        range?.let { c.setRequestProperty("Range", it) }
        val status = c.responseCode
        val body = if (status >= 400) c.errorStream else c.inputStream
        return MediaResponse(
            status,
            c.contentType ?: fallbackType,
            c.getHeaderField("Content-Length")?.toLongOrNull(),
            c.getHeaderField("Content-Range"),
            body,
        )
    }
}

/**
 * Publishes tracks through a [LanMediaServer]: a local file as is, a torrent through the
 * engine's stream. [openUri] opens what isn't a plain path, such as an Android content URI.
 */
class TrackPublisher(
    private val sources: SourceResolver,
    private val streaming: Streaming?,
    private val openUri: (String) -> Pair<ServedMedia, String?>? = { null },
    private val server: LanMediaServer = LanMediaServer(),
) : MediaPublisher {
    override fun open(deviceHost: String) = server.start(LanMediaServer.localAddressFor(deviceHost))

    override fun publish(track: Track): RemoteMedia? {
        val (media, name) = when (val p = sources.playable(track.id)) {
            is Playable.Local -> if (p.path.contains("://")) {
                openUri(p.path) ?: return null
            } else {
                val file = File(p.path)
                SeekableMedia.file(file, mimeOf(file.name)) to file.name
            }
            is Playable.Stream -> {
                val engine = streaming ?: return null
                val info = sources.ensureAdded(p.infoHash)
                val name = info.files.firstOrNull { it.index == p.file }?.path
                LoopbackMedia(engine.streamUrl(p.infoHash, p.file), mimeOf(name)) to name
            }
            null -> return null
        }
        val url = server.publish(media, name?.substringAfterLast('.', "")?.lowercase())
        return RemoteMedia(url, mimeOf(name), track.title, track.artistName, track.albumTitle, track.artworkUrl, track.durationMs)
    }

    override fun close() = server.stop()
}

/** A MIME type from a file name; devices refuse media typed as plain bytes. */
fun mimeOf(name: String?): String = when (name?.substringAfterLast('.', "")?.lowercase()) {
    "mp3" -> "audio/mpeg"
    "flac" -> "audio/flac"
    "m4a", "m4b", "aac" -> "audio/mp4"
    "ogg", "oga" -> "audio/ogg"
    "opus" -> "audio/ogg"
    "wav" -> "audio/wav"
    "webm" -> "audio/webm"
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    else -> "audio/mpeg"
}

private fun InputStream.limited(bytes: Long): InputStream = object : InputStream() {
    private var left = bytes

    override fun read(): Int {
        if (left <= 0) return -1
        return this@limited.read().also { if (it >= 0) left-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = this@limited.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }

    override fun close() = this@limited.close()
}
