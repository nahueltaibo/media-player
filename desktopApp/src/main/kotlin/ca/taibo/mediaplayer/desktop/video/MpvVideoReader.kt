package ca.taibo.mediaplayer.desktop.video

import ca.taibo.mediaplayer.library.AudioFile
import ca.taibo.mediaplayer.library.VideoInfo
import ca.taibo.mediaplayer.library.VideoReader
import com.sun.jna.Pointer
import java.io.File
import java.util.Locale

/**
 * Reads a video file's length, size, codec and HDR, and a still for its card, with a muted mpv
 * that shows nothing. Each call opens its own mpv, so scans can run beside a playing video.
 */
class MpvVideoReader : VideoReader {
    override fun read(file: AudioFile): VideoInfo = open(file.uri, startMs = null) { mpv, handle ->
        val video = (0 until (mpv.string(handle, "track-list/count")?.toIntOrNull() ?: 0))
            .firstOrNull { mpv.string(handle, "track-list/$it/type") == "video" }
        fun track(name: String) = video?.let { mpv.string(handle, "track-list/$it/$name") }
        VideoInfo(
            durationMs = mpv.double(handle, "duration")?.let { (it * 1000).toLong() },
            width = track("demux-w")?.toIntOrNull(),
            height = track("demux-h")?.toIntOrNull(),
            // PQ is HDR10 and Dolby Vision; HLG the broadcast kind.
            hdr = mpv.string(handle, "video-params/gamma") in setOf("pq", "hlg"),
            codec = codecOf(track("codec")),
        )
    } ?: VideoInfo()

    override fun frame(file: AudioFile, atMs: Long): ByteArray? = open(file.uri, startMs = atMs) { mpv, handle ->
        val out = File.createTempFile("still", ".jpg")
        try {
            if (mpv.command(handle, "screenshot-to-file", out.path, "video") < 0) null else out.readBytes().takeIf { it.isNotEmpty() }
        } finally {
            out.delete()
        }
    }

    /** Opens [path] paused at [startMs], waits until its first picture is decoded, and reads it with [block]. */
    private fun <T> open(path: String, startMs: Long?, block: (MpvLibrary, Pointer) -> T): T? {
        val mpv = Mpv.library.getOrNull() ?: return null
        val handle = Mpv.create(
            mapOf(
                "vo" to "null",
                "ao" to "null",
                "pause" to "yes",
                "idle" to "yes",
                "terminal" to "no",
                "sub-auto" to "no",
                "sid" to "no",
                "hr-seek" to "yes",
                // A card's width, as on the phone.
                "vf" to "scale=$STILL_WIDTH:-2",
                "screenshot-format" to "jpg",
                "screenshot-jpeg-quality" to "80",
                "ytdl" to "no",
            ) + listOfNotNull(startMs?.let { "start" to "%.3f".format(Locale.ROOT, it / 1000.0) }),
        )
        try {
            if (mpv.command(handle, "loadfile", path) < 0) return null
            // Loaded, then shown at the start position: the picture and its HDR are known after that.
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var loaded = false
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return if (loaded) block(mpv, handle) else null
                val event = MpvEvent(mpv.mpv_wait_event(handle, left / 1000.0))
                when (event.id) {
                    Mpv.EVENT_FILE_LOADED -> loaded = true
                    Mpv.EVENT_PLAYBACK_RESTART -> if (loaded) return block(mpv, handle)
                    Mpv.EVENT_END_FILE, Mpv.EVENT_SHUTDOWN -> return if (loaded) block(mpv, handle) else null
                }
            }
        } finally {
            mpv.mpv_terminate_destroy(handle)
        }
    }

    private companion object {
        const val STILL_WIDTH = 480
        const val TIMEOUT_MS = 15_000L

        fun codecOf(mpv: String?) = when (mpv) {
            "hevc", "h264", "av1", "vp9", "vp8", "mpeg4" -> mpv
            "mpeg2video" -> "mpeg2"
            else -> null
        }
    }
}
