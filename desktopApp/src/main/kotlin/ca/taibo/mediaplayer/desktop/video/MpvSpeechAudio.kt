package ca.taibo.mediaplayer.desktop.video

import ca.taibo.mediaplayer.video.PcmSink
import ca.taibo.mediaplayer.video.SpeechAudio
import com.sun.jna.Pointer
import java.io.File
import java.util.Locale

/**
 * Decodes a video's audio for the subtitle timing check with its own muted mpv: no picture, and
 * audio written to a temporary file as fast as it decodes (mpv's `pcm` output runs untimed), at
 * 16 kHz mono. With 5.1 or 7.1 audio only the centre channel is kept, since that's where the
 * dialogue is. Runs beside a playing video.
 */
class MpvSpeechAudio(private val log: (String) -> Unit = {}) : SpeechAudio {
    override fun decode(location: String, lengthMs: Long, sink: PcmSink): Boolean {
        val mpv = Mpv.library.getOrNull() ?: return false
        val out = File.createTempFile("speech", ".pcm")
        try {
            val handle = Mpv.create(
                mapOf(
                    "vo" to "null",
                    "vid" to "no",
                    "sid" to "no",
                    "sub-auto" to "no",
                    "ao" to "pcm",
                    "ao-pcm-file" to out.path,
                    "ao-pcm-waveheader" to "no",
                    "audio-samplerate" to SAMPLE_RATE.toString(),
                    "audio-format" to "s16",
                    "audio-channels" to "mono",
                    "end" to "%.3f".format(Locale.ROOT, lengthMs / 1000.0),
                    "pause" to "yes",
                    "idle" to "yes",
                    "terminal" to "no",
                    "ytdl" to "no",
                ),
            )
            try {
                if (!run(mpv, handle, location, out, sink)) return false
            } finally {
                mpv.mpv_terminate_destroy(handle)
            }
            if (out.length() < SAMPLE_RATE * 2L) return false
            sink.format(SAMPLE_RATE, 1)
            out.inputStream().buffered().use { input ->
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val n = input.readNBytes(buffer, 0, buffer.size)
                    if (n <= 0) break
                    sink.pcm(buffer, n - n % 2)
                }
            }
            return true
        } finally {
            out.delete()
        }
    }

    /**
     * Loads [location] paused, picks the dialogue channel, then plays it to the end or [TIMEOUT_MS],
     * telling [sink] how much of it is in [out] as it goes. False when [sink] asks it to stop.
     */
    private fun run(mpv: MpvLibrary, handle: Pointer, location: String, out: File, sink: PcmSink): Boolean {
        if (mpv.command(handle, "loadfile", location) < 0) return false
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var playing = false
        while (true) {
            val left = deadline - System.currentTimeMillis()
            // Out of time, as with a slow stream: what was decoded so far still counts.
            if (left <= 0) return playing
            val event = MpvEvent(mpv.mpv_wait_event(handle, minOf(left, POLL_MS) / 1000.0))
            if (playing && !sink.decoded(out.length() / (SAMPLE_RATE * 2.0))) return false
            when (event.id) {
                Mpv.EVENT_FILE_LOADED -> {
                    val channels = audioChannels(mpv, handle) ?: return false
                    if (channels >= 6) mpv.mpv_set_property_string(handle, "af", "lavfi=[pan=mono|c0=FC]")
                    log("Decoding speech from $channels-channel audio")
                    mpv.mpv_set_property_string(handle, "pause", "no")
                    playing = true
                }
                Mpv.EVENT_END_FILE, Mpv.EVENT_SHUTDOWN -> return playing
            }
        }
    }

    /** The selected audio track's channel count; null without audio. */
    private fun audioChannels(mpv: MpvLibrary, handle: Pointer): Int? {
        val count = mpv.string(handle, "track-list/count")?.toIntOrNull() ?: return null
        val audio = (0 until count).filter { mpv.string(handle, "track-list/$it/type") == "audio" }
        val track = audio.firstOrNull { mpv.string(handle, "track-list/$it/selected") == "yes" } ?: audio.firstOrNull() ?: return null
        return mpv.string(handle, "track-list/$track/demux-channel-count")?.toIntOrNull() ?: 2
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK = 64 * 1024

        /** How often the decoded length is passed on. */
        const val POLL_MS = 250L

        /** A stream that downloads slowly gives up here, keeping what it decoded. */
        const val TIMEOUT_MS = 5 * 60_000L
    }
}
