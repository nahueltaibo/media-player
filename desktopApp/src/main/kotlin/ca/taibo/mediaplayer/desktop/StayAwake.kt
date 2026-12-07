package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.playback.PlayerState
import ca.taibo.mediaplayer.playback.VideoState
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** How awake the PC must stay for what is playing. */
enum class Awake {
    /** Windows may dim the screen and sleep as usual. */
    None,

    /** The PC stays on, but the screen may turn off, as while music or a book plays. */
    System,

    /** The screen stays on too, as while a video plays here. */
    Display,
}

/**
 * A video playing or loading here keeps the screen on. A video on a cast device, or music or a
 * book playing, keeps only the PC on, since this app streams to the device and must not sleep.
 * Paused, ended or failed, nothing is held.
 */
fun awakeFor(video: VideoState?, music: PlayerState): Awake {
    val videoOn = video?.item != null && (video.playing || video.buffering) && !video.ended && video.error == null
    return when {
        videoOn && video?.castingTo == null -> Awake.Display
        videoOn || music.playing -> Awake.System
        else -> Awake.None
    }
}

/** Holds Windows awake as [awakeFor] says, for as long as [scope] runs. Elsewhere it does nothing. */
fun keepAwake(scope: CoroutineScope, video: StateFlow<VideoState>?, music: StateFlow<PlayerState>, log: (String) -> Unit) {
    val power = WindowsPowerRequest.create(log) ?: return
    scope.launch {
        combine(video ?: flowOf(null), music) { v, m -> awakeFor(v, m) }
            .distinctUntilChanged()
            .collect { power.hold(it) }
    }.invokeOnCompletion { power.hold(Awake.None) }
}

/**
 * A Windows power request, the way media players ask Windows not to sleep: it isn't tied to a
 * thread, as SetThreadExecutionState is, and `powercfg /requests` lists it with its reason.
 * mpv's own stop-screensaver can't help, because the picture is drawn into the app's window, not mpv's.
 */
internal class WindowsPowerRequest private constructor(private val handle: Pointer, private val log: (String) -> Unit) {
    private var held = Awake.None

    @Synchronized
    fun hold(awake: Awake) {
        if (awake == held) return
        val wantSystem = awake != Awake.None
        val wantDisplay = awake == Awake.Display
        set(SYSTEM_REQUIRED, had = held != Awake.None, want = wantSystem)
        set(DISPLAY_REQUIRED, had = held == Awake.Display, want = wantDisplay)
        held = awake
    }

    private fun set(type: Int, had: Boolean, want: Boolean) {
        if (had == want) return
        val ok = if (want) Kernel32.INSTANCE.PowerSetRequest(handle, type) else Kernel32.INSTANCE.PowerClearRequest(handle, type)
        if (!ok) log("Power request $type ${if (want) "set" else "clear"} failed: ${Native.getLastError()}")
    }

    /** REASON_CONTEXT with a plain reason; the padding fills its union to the size of the detailed form. */
    @Structure.FieldOrder("Version", "Flags", "SimpleReasonString", "pad1", "pad2")
    class ReasonContext : Structure() {
        @JvmField var Version: Int = 0

        @JvmField var Flags: Int = SIMPLE_STRING

        @JvmField var SimpleReasonString: WString? = null

        @JvmField var pad1: Pointer? = null

        @JvmField var pad2: Pointer? = null
    }

    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun PowerCreateRequest(context: ReasonContext): Pointer?

        fun PowerSetRequest(request: Pointer, type: Int): Boolean

        fun PowerClearRequest(request: Pointer, type: Int): Boolean

        companion object {
            val INSTANCE: Kernel32 by lazy {
                Native.load("kernel32", Kernel32::class.java)
            }
        }
    }

    companion object {
        private const val DISPLAY_REQUIRED = 0
        private const val SYSTEM_REQUIRED = 1
        private const val SIMPLE_STRING = 1
        private const val REASON = "Media Player is playing"

        val available = System.getProperty("os.name").startsWith("Windows")

        /** Null off Windows, or if Windows refused one; then the PC sleeps as it would anyway. */
        fun create(log: (String) -> Unit): WindowsPowerRequest? {
            if (!available) return null
            return runCatching {
                val context = ReasonContext().apply { SimpleReasonString = WString(REASON) }
                val handle = Kernel32.INSTANCE.PowerCreateRequest(context)
                // INVALID_HANDLE_VALUE is -1.
                if (handle == null || Pointer.nativeValue(handle) == -1L) error("error ${Native.getLastError()}")
                WindowsPowerRequest(handle, log)
            }.onFailure { log("Can't keep the PC awake: ${it.message}") }.getOrNull()
        }
    }
}
