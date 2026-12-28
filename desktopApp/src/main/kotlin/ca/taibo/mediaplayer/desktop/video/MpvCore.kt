package ca.taibo.mediaplayer.desktop.video

import com.sun.jna.Pointer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** One mpv track as `track-list` lists it. */
internal data class MpvTrack(
    val id: Int,
    /** `audio`, `video` or `sub`. */
    val type: String,
    val language: String?,
    val title: String?,
    val selected: Boolean,
    val forced: Boolean,
    val default: Boolean,
    /** The file or URL an added subtitle was read from; null for one in the video. */
    val externalFile: String?,
)

/**
 * An mpv core that plays video for the app: it renders through [renderer] and reports events to
 * [onEvent] on its own thread. [extraOptions] are for tests, such as no audio device. Property and command
 * calls may come from any thread, and do nothing once [close] has begun.
 */
internal class MpvCore(extraOptions: Map<String, String> = emptyMap(), private val onEvent: (MpvEvent) -> Unit) {
    private val mpv = Mpv.library.getOrThrow()
    private val handle: Pointer = Mpv.create(
        mapOf(
            // The app draws the picture; mpv hands it frames.
            "vo" to "libmpv",
            // Hardware decoding that copies frames back, as the software renderer needs.
            "hwdec" to "auto-copy",
            // Stays on the last frame at the end, so the app can tell it ended.
            "keep-open" to "yes",
            "idle" to "yes",
            "input-default-bindings" to "no",
            "osc" to "no",
            "terminal" to "no",
            // The library lists a video's subtitle files; the app adds them itself.
            "sub-auto" to "no",
            "audio-client-name" to "Media Player",
            "title" to "Media Player",
            // Streams come from the torrent engine on this computer; it already reads ahead.
            "cache" to "yes",
            "demuxer-max-bytes" to "150MiB",
            "demuxer-readahead-secs" to "30",
            // A torrent may wait for peers, and a server may take half a minute to start converting.
            "network-timeout" to "60",
            "ytdl" to "no",
            // Finds black bars stored in the picture, which BlackBars then crops.
            "vf" to BlackBars.FILTER,
        ) + extraOptions,
    )
    val renderer = MpvRenderer(mpv, handle)

    @Volatile private var running = true

    // Calls hold it to read, so none is still inside mpv when [close] destroys it: mpv aborts the app then.
    private val gate = ReentrantReadWriteLock()
    private var open = true

    private fun <T> using(closed: T, call: () -> T): T = gate.read { if (open) call() else closed }

    private val events = Thread(::loop, "mpv-events").apply {
        isDaemon = true
        start()
    }

    init {
        mpv.mpv_observe_property(handle, TRACKS_CHANGED, "track-list", Mpv.FORMAT_NONE)
    }

    fun command(vararg args: String): Int = using(CLOSED) { mpv.command(handle, *args) }

    /** As [command], without waiting for it: an event with the same [userdata] says how it went. */
    fun commandAsync(userdata: Long, vararg args: String): Int = using(CLOSED) { mpv.mpv_command_async(handle, userdata, arrayOf(*args, null)) }

    fun set(name: String, value: String): Int = using(CLOSED) { mpv.mpv_set_property_string(handle, name, value) }

    fun string(name: String): String? = using(null) { mpv.string(handle, name) }

    fun double(name: String): Double? = using(null) { mpv.double(handle, name) }

    fun flag(name: String): Boolean = using(false) { mpv.flag(handle, name) }

    fun errorText(code: Int): String = mpv.mpv_error_string(code)

    /**
     * Makes mpv's player loop run once more. It can miss the wake-up it waits for when a new crop or
     * zoom arrives as a frame ends, and then the picture freezes. Observing a property wakes it, and
     * changes nothing.
     */
    fun nudge() = using(Unit) {
        mpv.mpv_observe_property(handle, NUDGE, "pause", Mpv.FORMAT_NONE)
        mpv.mpv_unobserve_property(handle, NUDGE)
        Unit
    }

    fun tracks(): List<MpvTrack> {
        val count = string("track-list/count")?.toIntOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { n ->
            fun p(name: String) = string("track-list/$n/$name")
            val id = p("id")?.toIntOrNull() ?: return@mapNotNull null
            MpvTrack(
                id = id,
                type = p("type") ?: return@mapNotNull null,
                language = p("lang"),
                title = p("title"),
                selected = p("selected") == "yes",
                forced = p("forced") == "yes",
                default = p("default") == "yes",
                externalFile = p("external-filename").takeIf { p("external") == "yes" },
            )
        }
    }

    fun close() {
        gate.write { open = false }
        running = false
        renderer.close()
        mpv.mpv_wakeup(handle)
        events.join(2_000)
        mpv.mpv_terminate_destroy(handle)
    }

    private fun loop() {
        while (running) {
            val event = MpvEvent(mpv.mpv_wait_event(handle, -1.0))
            if (event.id == Mpv.EVENT_SHUTDOWN) return
            if (event.id != 0) runCatching { onEvent(event) }.onFailure { System.err.println("Video: event failed: $it") }
        }
    }

    companion object {
        /** Userdata of the `track-list` change events. */
        const val TRACKS_CHANGED = 1L
        private const val NUDGE = 2L

        /** The first userdata free for [commandAsync]. */
        const val FIRST_ASYNC = 100L

        /** mpv's MPV_ERROR_UNINITIALIZED, for calls after [close]. */
        private const val CLOSED = -3
    }
}
