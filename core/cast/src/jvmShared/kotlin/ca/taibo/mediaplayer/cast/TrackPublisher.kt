package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.engine.Streaming
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import java.io.File
import java.io.IOException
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
 * [size], the file's length, fills in a range's total when the engine leaves it out, as
 * receivers need it to seek.
 */
class LoopbackMedia(private val url: String, private val fallbackType: String, private val size: Long? = null) : ServedMedia {
    override fun open(range: String?): MediaResponse {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        // A torrent may wait for peers before its first bytes.
        c.readTimeout = 60_000
        range?.let { c.setRequestProperty("Range", it) }
        val status = c.responseCode
        val body = if (status >= 400) c.errorStream else c.inputStream
        val range = c.getHeaderField("Content-Range")
        return MediaResponse(
            status,
            // Devices refuse media typed as plain bytes.
            c.contentType?.takeUnless { it.startsWith("application/octet-stream") } ?: fallbackType,
            c.getHeaderField("Content-Length")?.toLongOrNull(),
            if (size != null && range != null && range.endsWith("/*")) range.dropLast(1) + size else range,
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
        val (media, name) = source(track.id, video = false) ?: return null
        val url = server.publish(media, extensionOf(name))
        return RemoteMedia(url, mimeOf(name), track.title, track.artistName, track.albumTitle, track.artworkUrl, track.durationMs)
    }

    /**
     * Serves the video and each subtitle that can show on a device, as WebVTT, and an SRT one
     * also as SubRip for DLNA TVs. A torrent's subtitles are relayed from the engine.
     */
    override fun publishVideo(id: MediaId, meta: VideoMeta, subtitles: List<SubtitleSource>): RemoteMedia? {
        val (media, name) = source(id, video = true) ?: return null
        val url = server.publish(media, extensionOf(name))
        var trackId = 0L
        val served = subtitles.mapNotNull { s ->
            val format = subtitleFormat(s) ?: return@mapNotNull null
            val text = SubtitleText { readSubtitle(s) }
            val vtt = server.publish(TextMedia(VTT) { text.vtt(format) }, "vtt")
            val srt = if (format == SubtitleFormat.Srt) server.publish(TextMedia(SRT) { text.decoded() }, "srt") else null
            RemoteSubtitle(++trackId, s.id, vtt, srt, s.language, s.label)
        }
        return RemoteMedia(url, mimeOf(name, video = true), meta.title, null, null, meta.artworkUrl, meta.durationMs, meta, served)
    }

    // The item's bytes and its file name, for the type.
    private fun source(id: MediaId, video: Boolean): Pair<ServedMedia, String?>? = when (val p = sources.playable(id)) {
        is PlaySource.Local -> if (p.path.contains("://")) {
            openUri(p.path)
        } else {
            val file = File(p.path)
            SeekableMedia.file(file, mimeOf(file.name, video)) to file.name
        }
        // The original, relayed, so the device never gets the user's token.
        PlaySource.Server -> sources.serverFile(id)?.let { f ->
            LoopbackMedia(f.url, mimeOf(f.name, video), f.sizeBytes) to f.name
        }
        is PlaySource.Stream -> streaming?.let { engine ->
            val info = sources.ensureAdded(p.infoHash)
            val file = info.files.firstOrNull { it.index == p.file }
            LoopbackMedia(engine.streamUrl(p.infoHash, p.file), mimeOf(file?.path, video), file?.sizeBytes) to file?.path
        }
        null -> null
    }

    private fun readSubtitle(s: SubtitleSource): ByteArray {
        val body = when {
            s.loopback -> LoopbackMedia(s.location, SRT).open(null).also { if (it.status >= 400) throw IOException("the subtitle isn't ready") }.body
            s.location.contains("://") -> openUri(s.location)?.first?.open(null)?.body
            else -> File(s.location).inputStream()
        } ?: throw IOException("the subtitle can't be read")
        return body.use { it.readCapped(MAX_SUBTITLE_BYTES) }
    }

    override fun close() = server.stop()
}

/**
 * A MIME type from a file name; devices refuse media typed as plain bytes. For a [video], WebM
 * is video and an unknown type guesses MP4, the most widely played.
 */
fun mimeOf(name: String?, video: Boolean = false): String = when (name?.substringAfterLast('.', "")?.lowercase()) {
    "mp3" -> "audio/mpeg"
    "flac" -> "audio/flac"
    "m4a", "m4b", "aac" -> "audio/mp4"
    "ogg", "oga" -> "audio/ogg"
    "opus" -> "audio/ogg"
    "wav" -> "audio/wav"
    "webm" -> if (video) "video/webm" else "audio/webm"
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "avi" -> "video/x-msvideo"
    "mov" -> "video/quicktime"
    "ts", "m2ts", "mts" -> "video/mp2t"
    else -> if (video) "video/mp4" else "audio/mpeg"
}

private fun extensionOf(name: String?) = name?.substringAfterLast('.', "")?.lowercase()

private const val VTT = "text/vtt; charset=utf-8"
private const val SRT = "application/x-subrip; charset=utf-8"
private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024

private fun InputStream.readCapped(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        out.write(buffer, 0, n)
        if (out.size() > max) throw IOException("the subtitle is too large")
    }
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
