package ca.taibo.mediaplayer.desktop.video

import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import ca.taibo.mediaplayer.ui.app.FullscreenControl
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.Window

/**
 * Full screen for the app's window. On Windows, Compose's full screen keeps the title bar, so
 * this takes the window's frame off and fits it to its monitor, as browsers do, and puts both
 * back after. Elsewhere it uses Compose's own. Call it on the UI thread.
 */
class WindowFullscreen(private val state: WindowState) : FullscreenControl {
    /** The window, once it is shown. */
    var window: Window? = null

    private val _on = MutableStateFlow(false)
    override val on: StateFlow<Boolean> = _on.asStateFlow()

    private val windows = System.getProperty("os.name").lowercase().startsWith("windows")
    private var saved: Saved? = null
    private var placement = WindowPlacement.Floating

    private class Saved(val style: Long, val exStyle: Long, val rect: IntArray, val maximized: Boolean)

    override fun toggle() = if (_on.value) exit() else enter()

    fun enter() {
        if (_on.value) return
        if (!windows) {
            placement = state.placement
            state.placement = WindowPlacement.Fullscreen
            _on.value = true
            return
        }
        val user32 = User32.instance ?: return
        val hwnd = window?.let { runCatching { Native.getWindowPointer(it) }.getOrNull() } ?: return
        val maximized = user32.IsZoomed(hwnd)
        // A maximized window keeps to the work area, so it is restored first, as Chromium does.
        if (maximized) user32.SendMessageW(hwnd, WM_SYSCOMMAND, SC_RESTORE, 0)
        val style = user32.GetWindowLongPtrW(hwnd, GWL_STYLE)
        val exStyle = user32.GetWindowLongPtrW(hwnd, GWL_EXSTYLE)
        val rect = Memory(16)
        user32.GetWindowRect(hwnd, rect)
        saved = Saved(style, exStyle, rect.getIntArray(0, 4), maximized)
        user32.SetWindowLongPtrW(hwnd, GWL_STYLE, style and (WS_CAPTION or WS_THICKFRAME).inv())
        user32.SetWindowLongPtrW(hwnd, GWL_EXSTYLE, exStyle and (WS_EX_DLGMODALFRAME or WS_EX_WINDOWEDGE or WS_EX_CLIENTEDGE or WS_EX_STATICEDGE).inv())
        val info = Memory(40).apply {
            clear()
            setInt(0, 40)
        }
        user32.GetMonitorInfoW(user32.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST), info)
        val (l, t, r, b) = info.getIntArray(4, 4).toList()
        user32.SetWindowPos(hwnd, null, l, t, r - l, b - t, SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED)
        _on.value = true
    }

    override fun exit() {
        if (!_on.value) return
        _on.value = false
        if (!windows) {
            state.placement = placement
            return
        }
        val s = saved ?: return
        saved = null
        val user32 = User32.instance ?: return
        val hwnd = window?.let { runCatching { Native.getWindowPointer(it) }.getOrNull() } ?: return
        user32.SetWindowLongPtrW(hwnd, GWL_STYLE, s.style)
        user32.SetWindowLongPtrW(hwnd, GWL_EXSTYLE, s.exStyle)
        val (l, t, r, b) = s.rect.toList()
        user32.SetWindowPos(hwnd, null, l, t, r - l, b - t, SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED)
        if (s.maximized) user32.SendMessageW(hwnd, WM_SYSCOMMAND, SC_MAXIMIZE, 0)
    }

    @Suppress("FunctionName")
    private interface User32 : Library {
        fun IsZoomed(hwnd: Pointer): Boolean

        fun SendMessageW(hwnd: Pointer, msg: Int, wParam: Long, lParam: Long): Long

        fun GetWindowLongPtrW(hwnd: Pointer, index: Int): Long

        fun SetWindowLongPtrW(hwnd: Pointer, index: Int, value: Long): Long

        fun GetWindowRect(hwnd: Pointer, rect: Pointer): Boolean

        fun MonitorFromWindow(hwnd: Pointer, flags: Int): Pointer?

        fun GetMonitorInfoW(monitor: Pointer?, info: Pointer): Boolean

        fun SetWindowPos(hwnd: Pointer, after: Pointer?, x: Int, y: Int, cx: Int, cy: Int, flags: Int): Boolean

        companion object {
            val instance: User32? by lazy { runCatching { Native.load("user32", User32::class.java) }.getOrNull() }
        }
    }

    private companion object {
        const val GWL_STYLE = -16
        const val GWL_EXSTYLE = -20
        const val WS_CAPTION = 0x00C00000L
        const val WS_THICKFRAME = 0x00040000L
        const val WS_EX_DLGMODALFRAME = 0x00000001L
        const val WS_EX_WINDOWEDGE = 0x00000100L
        const val WS_EX_CLIENTEDGE = 0x00000200L
        const val WS_EX_STATICEDGE = 0x00020000L
        const val WM_SYSCOMMAND = 0x0112
        const val SC_RESTORE = 0xF120L
        const val SC_MAXIMIZE = 0xF030L
        const val MONITOR_DEFAULTTONEAREST = 2
        const val SWP_NOZORDER = 0x0004
        const val SWP_NOACTIVATE = 0x0010
        const val SWP_FRAMECHANGED = 0x0020
    }
}
