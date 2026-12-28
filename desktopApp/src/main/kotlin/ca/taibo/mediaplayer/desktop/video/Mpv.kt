package ca.taibo.mediaplayer.desktop.video

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.io.File

/**
 * The parts of libmpv's client and render APIs the desktop video player uses, through JNA.
 * Every call is thread safe on mpv's side, except the render context's, which stay on one thread.
 */
@Suppress("FunctionName")
internal interface MpvLibrary : Library {
    fun mpv_client_api_version(): Long

    fun mpv_create(): Pointer?

    fun mpv_initialize(handle: Pointer): Int

    fun mpv_terminate_destroy(handle: Pointer)

    fun mpv_set_option_string(handle: Pointer, name: String, data: String): Int

    fun mpv_set_property_string(handle: Pointer, name: String, data: String): Int

    fun mpv_get_property_string(handle: Pointer, name: String): Pointer?

    fun mpv_free(data: Pointer)

    fun mpv_command(handle: Pointer, args: Array<String?>): Int

    fun mpv_command_async(handle: Pointer, replyUserdata: Long, args: Array<String?>): Int

    fun mpv_observe_property(handle: Pointer, replyUserdata: Long, name: String, format: Int): Int

    fun mpv_unobserve_property(handle: Pointer, userdata: Long): Int

    fun mpv_wait_event(handle: Pointer, timeout: Double): Pointer

    fun mpv_wakeup(handle: Pointer)

    fun mpv_error_string(error: Int): String

    fun mpv_render_context_create(result: PointerByReference, handle: Pointer, params: Pointer): Int

    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: UpdateCallback?, data: Pointer?)

    fun mpv_render_context_update(ctx: Pointer): Long

    fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int

    fun mpv_render_context_free(ctx: Pointer)

    /** Called on one of mpv's threads when there is a new frame to render. It must not call mpv. */
    fun interface UpdateCallback : Callback {
        fun invoke(data: Pointer?)
    }
}

@Suppress("FunctionName")
private interface LibC : Library {
    fun setlocale(category: Int, locale: String?): Pointer?
}

internal object Mpv {
    const val EVENT_SHUTDOWN = 1
    const val EVENT_COMMAND_REPLY = 5
    const val EVENT_END_FILE = 7
    const val EVENT_FILE_LOADED = 8
    const val EVENT_PLAYBACK_RESTART = 21
    const val EVENT_PROPERTY_CHANGE = 22
    const val END_FILE_REASON_ERROR = 4
    const val FORMAT_NONE = 0

    const val RENDER_PARAM_INVALID = 0
    const val RENDER_PARAM_API_TYPE = 1
    const val RENDER_PARAM_SW_SIZE = 17
    const val RENDER_PARAM_SW_FORMAT = 18
    const val RENDER_PARAM_SW_STRIDE = 19
    const val RENDER_PARAM_SW_POINTER = 20
    const val RENDER_UPDATE_FRAME = 1L

    /** The names libmpv's builds use: Linux, then Windows builds old and new. */
    private val names = listOf("mpv", "libmpv-2", "mpv-2", "mpv-1", "libmpv")

    /** libmpv, or why it didn't load. Looked for beside the app first, as the installer puts it there. */
    val library: Result<MpvLibrary> by lazy {
        runCatching {
            System.getProperty("compose.application.resources.dir")?.let { dir ->
                if (File(dir).isDirectory) names.forEach { NativeLibrary.addSearchPath(it, dir) }
            }
            System.getenv("MPV_LIBRARY_DIR")?.let { dir -> names.forEach { NativeLibrary.addSearchPath(it, dir) } }
            var failure: Throwable? = null
            // mpv takes UTF-8 everywhere; JNA would use the system's own encoding, which on Windows lacks most letters.
            for (name in names) {
                val loaded = runCatching { Native.load(name, MpvLibrary::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")) }
                loaded.onSuccess { return@runCatching it }.onFailure { failure = failure ?: it }
            }
            throw IllegalStateException("libmpv isn't installed", failure)
        }
    }

    /**
     * A new mpv core with [options] set, initialized. mpv refuses to start unless numbers are
     * formatted the C way, which the JVM changes on Linux and macOS.
     */
    fun create(options: Map<String, String>): Pointer {
        val mpv = library.getOrThrow()
        if (!System.getProperty("os.name").lowercase().startsWith("windows")) {
            runCatching { Native.load("c", LibC::class.java).setlocale(LC_NUMERIC, "C") }
        }
        val handle = mpv.mpv_create() ?: throw IllegalStateException("mpv didn't start")
        options.forEach { (name, value) -> mpv.mpv_set_option_string(handle, name, value) }
        check(mpv, mpv.mpv_initialize(handle), "start")
        return handle
    }

    fun check(mpv: MpvLibrary, code: Int, what: String) {
        if (code < 0) throw IllegalStateException("mpv couldn't $what: ${mpv.mpv_error_string(code)}")
    }

    private const val LC_NUMERIC = 1
}

/** A property's value as a string, or null when it has none now. */
internal fun MpvLibrary.string(handle: Pointer, name: String): String? {
    val p = mpv_get_property_string(handle, name) ?: return null
    return try {
        p.getString(0, "UTF-8")
    } finally {
        mpv_free(p)
    }
}

internal fun MpvLibrary.double(handle: Pointer, name: String): Double? = string(handle, name)?.toDoubleOrNull()

internal fun MpvLibrary.flag(handle: Pointer, name: String): Boolean = string(handle, name) == "yes"

/** Runs an mpv command; its arguments need no quoting. */
internal fun MpvLibrary.command(handle: Pointer, vararg args: String): Int = mpv_command(handle, arrayOf(*args, null))

/** An mpv event as `mpv_wait_event` returns it. */
internal class MpvEvent(p: Pointer) {
    val id: Int = p.getInt(0)
    val error: Int = p.getInt(4)
    val userdata: Long = p.getLong(8)
    private val data: Pointer? = if (id == Mpv.EVENT_END_FILE) p.getPointer(16) else null

    // Read now: mpv frees the event's data on the next wait.

    /** For an end-file event: why the file ended, and mpv's error code when it failed. */
    val endReason: Int = data?.getInt(0) ?: -1
    val endError: Int = data?.getInt(4) ?: 0
}

/** A null-terminated `mpv_render_param` array, kept alive with the memory its values point to. */
internal class RenderParams(entries: List<Pair<Int, Pointer?>>) {
    private val entrySize = 8L + Native.POINTER_SIZE
    val memory = Memory(entrySize * (entries.size + 1)).apply { clear() }

    init {
        entries.forEachIndexed { n, (type, value) ->
            memory.setInt(n * entrySize, type)
            memory.setPointer(n * entrySize + 8, value)
        }
    }
}

internal fun cString(text: String): Memory {
    val bytes = text.toByteArray(Charsets.UTF_8)
    return Memory(bytes.size + 1L).apply {
        write(0, bytes, 0, bytes.size)
        setByte(bytes.size.toLong(), 0)
    }
}
