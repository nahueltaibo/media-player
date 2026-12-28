package ca.taibo.mediaplayer.desktop.video

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.swing.SwingUtilities
import kotlin.concurrent.withLock

/** A rendered picture, numbered so each new one differs from the last. Closed once replaced. */
class VideoFrame(val image: Image, val number: Long)

/**
 * Draws mpv's video, subtitles included, into memory with mpv's software renderer, at the size
 * the screen shows it, and hands each frame over as a Skia image. Compose draws it under the
 * shared controls, which a native video window would cover. All rendering stays on one thread.
 */
internal class MpvRenderer(private val mpv: MpvLibrary, private val handle: Pointer) {
    private val _frames = MutableStateFlow<VideoFrame?>(null)
    val frames: StateFlow<VideoFrame?> = _frames.asStateFlow()

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private var dirty = false
    private var running = true
    private var width = 0
    private var height = 0
    private var count = 0L
    private val pending = AtomicInteger()

    // Kept here so the garbage collector can't free it while mpv holds it.
    private val onUpdate = MpvLibrary.UpdateCallback { signal() }

    private val ready = CountDownLatch(1)

    private val thread = Thread(::run, "mpv-render").apply {
        isDaemon = true
        start()
    }

    init {
        // A file that loads before mpv has its renderer fails with no picture and no sound.
        ready.await(READY_WAIT_SECS, TimeUnit.SECONDS)
    }

    /** The size, in pixels, the picture is shown at; mpv scales and letterboxes to it. */
    fun resize(width: Int, height: Int) {
        lock.withLock {
            val w = width.coerceIn(0, MAX_SIDE)
            val h = height.coerceIn(0, MAX_SIDE)
            if (w == this.width && h == this.height) return
            this.width = w
            this.height = h
            dirty = true
            wake.signal()
        }
    }

    /** Forgets the last picture, as when a video closes. */
    fun clear() = SwingUtilities.invokeLater { swap(null) }

    /**
     * Shows [image] on the UI thread, where Compose draws, so the one it replaces is closed only
     * between draws; a recorded draw keeps its own reference. Frames the UI can't keep up with drop.
     */
    private fun show(image: Image) {
        if (pending.incrementAndGet() > MAX_PENDING) {
            pending.decrementAndGet()
            image.close()
            return
        }
        SwingUtilities.invokeLater {
            pending.decrementAndGet()
            swap(VideoFrame(image, ++count))
        }
    }

    private fun swap(frame: VideoFrame?) {
        val old = _frames.value
        _frames.value = frame
        old?.image?.close()
    }

    fun close() {
        lock.withLock {
            running = false
            wake.signal()
        }
        thread.join(2_000)
    }

    private fun signal() = lock.withLock {
        dirty = true
        wake.signal()
    }

    private fun run() {
        val apiType = cString("sw")
        val created = PointerByReference()
        val params = RenderParams(listOf(Mpv.RENDER_PARAM_API_TYPE to apiType))
        val code = try {
            mpv.mpv_render_context_create(created, handle, params.memory)
        } finally {
            ready.countDown()
        }
        if (code < 0) {
            System.err.println("Video: mpv's renderer didn't start: ${mpv.mpv_error_string(code)}")
            return
        }
        val ctx = created.value
        mpv.mpv_render_context_set_update_callback(ctx, onUpdate, null)
        val format = cString("bgr0")
        val size = Memory(8)
        val stride = Memory(Native.SIZE_T_SIZE.toLong())
        var buffer: Memory? = null
        var lastSize = 0 to 0
        try {
            while (true) {
                val (w, h) = lock.withLock {
                    while (running && !dirty) wake.await()
                    dirty = false
                    if (!running) return
                    width to height
                }
                val flags = mpv.mpv_render_context_update(ctx)
                if (w <= 0 || h <= 0) continue
                // A resize redraws the frame shown, even with no new one from mpv.
                val resized = lastSize != w to h
                if (flags and Mpv.RENDER_UPDATE_FRAME == 0L && !resized) continue
                val rowBytes = w * 4L
                val bytes = rowBytes * h
                if (buffer == null || buffer.size() != bytes) buffer = Memory(bytes)
                size.setInt(0, w)
                size.setInt(4, h)
                if (Native.SIZE_T_SIZE == 8) stride.setLong(0, rowBytes) else stride.setInt(0, rowBytes.toInt())
                val render = RenderParams(
                    listOf(
                        Mpv.RENDER_PARAM_SW_SIZE to size,
                        Mpv.RENDER_PARAM_SW_FORMAT to format,
                        Mpv.RENDER_PARAM_SW_STRIDE to stride,
                        Mpv.RENDER_PARAM_SW_POINTER to buffer,
                    ),
                )
                if (mpv.mpv_render_context_render(ctx, render.memory) < 0) continue
                lastSize = w to h
                val pixels = buffer.getByteArray(0, bytes.toInt())
                // bgr0 is Skia's BGRA with the alpha byte unused.
                val image = Image.makeRaster(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, rowBytes.toInt())
                show(image)
            }
        } finally {
            mpv.mpv_render_context_set_update_callback(ctx, null, null)
            mpv.mpv_render_context_free(ctx)
        }
    }

    private companion object {
        // 4K: past it, copying each frame costs more than the picture gains.
        const val MAX_SIDE = 4096
        const val MAX_PENDING = 2
        const val READY_WAIT_SECS = 5L
    }
}
