package ca.taibo.mediaplayer.desktop

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Window

/**
 * The Windows Open dialog (IFileOpenDialog), so picking a folder or a file looks and behaves as it
 * does in every other Windows app, instead of Swing's chooser. It runs on its own COM thread, owned
 * by the app's window so it opens over it, on the same monitor.
 */
internal object WindowsFileDialog {
    val available: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** The path picked, or null when cancelled. Throws when the dialog can't be shown. */
    suspend fun pick(owner: Window?, folders: Boolean, title: String): String? = withContext(Dispatchers.IO) {
        val hwnd = owner?.let { runCatching { Native.getWindowPointer(it) }.getOrNull() }
        var result: Result<String?> = Result.success(null)
        val thread = Thread({ result = runCatching { show(hwnd, folders, title) } }, "file-dialog")
        thread.start()
        thread.join()
        result.getOrThrow()
    }

    private fun show(hwnd: Pointer?, folders: Boolean, title: String): String? {
        val ole = NativeLibrary.getInstance("ole32")
        val init = ole.getFunction("CoInitializeEx").invokeInt(arrayOf(null, COINIT_APARTMENTTHREADED))
        try {
            val created = PointerByReference()
            val hr = ole.getFunction("CoCreateInstance")
                .invokeInt(arrayOf(guid(CLSID_FILE_OPEN_DIALOG), null, CLSCTX_INPROC_SERVER, guid(IID_FILE_OPEN_DIALOG), created))
            check(hr == 0) { "The Windows file dialog isn't available (0x${hr.toUInt().toString(16)})." }
            val dialog = created.value
            try {
                val options = IntByReference()
                dialog.call(GET_OPTIONS, options)
                dialog.call(SET_OPTIONS, options.value or FOS_FORCEFILESYSTEM or (if (folders) FOS_PICKFOLDERS else 0))
                dialog.call(SET_TITLE, WString(title))
                val shown = dialog.call(SHOW, hwnd)
                if (shown == ERROR_CANCELLED) return null
                check(shown == 0) { "The Windows file dialog failed (0x${shown.toUInt().toString(16)})." }
                val picked = PointerByReference()
                check(dialog.call(GET_RESULT, picked) == 0) { "The Windows file dialog returned nothing." }
                val item = picked.value
                try {
                    val name = PointerByReference()
                    check(item.call(GET_DISPLAY_NAME, SIGDN_FILESYSPATH, name) == 0) { "That isn't a folder on this PC." }
                    return try {
                        name.value.getWideString(0)
                    } finally {
                        ole.getFunction("CoTaskMemFree").invokeVoid(arrayOf(name.value))
                    }
                } finally {
                    item.call(RELEASE)
                }
            } finally {
                dialog.call(RELEASE)
            }
        } finally {
            if (init >= 0) ole.getFunction("CoUninitialize").invokeVoid(arrayOf())
        }
    }

    // Calls method [index] of a COM object's vtable, with the object as its first argument.
    private fun Pointer.call(index: Int, vararg args: Any?): Int {
        val method = getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE)
        return Function.getFunction(method, Function.ALT_CONVENTION).invokeInt(arrayOf(this, *args))
    }

    // A GUID in memory: three little-endian fields, then eight bytes as written.
    private fun guid(text: String): Memory {
        val hex = text.replace("-", "")
        return Memory(16).apply {
            setInt(0, hex.substring(0, 8).toLong(16).toInt())
            setShort(4, hex.substring(8, 12).toInt(16).toShort())
            setShort(6, hex.substring(12, 16).toInt(16).toShort())
            for (i in 0 until 8) setByte(8L + i, hex.substring(16 + 2 * i, 18 + 2 * i).toInt(16).toByte())
        }
    }

    private const val CLSID_FILE_OPEN_DIALOG = "DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7"
    private const val IID_FILE_OPEN_DIALOG = "D57C7288-D4AD-4768-BE02-9D969532D960"
    private const val COINIT_APARTMENTTHREADED = 2
    private const val CLSCTX_INPROC_SERVER = 1
    private const val FOS_PICKFOLDERS = 0x20
    private const val FOS_FORCEFILESYSTEM = 0x40
    private const val SIGDN_FILESYSPATH = 0x80058000.toInt()
    private const val ERROR_CANCELLED = 0x800704C7.toInt()

    // Vtable slots: IUnknown, then IModalWindow::Show, then IFileDialog; IShellItem::GetDisplayName.
    private const val RELEASE = 2
    private const val SHOW = 3
    private const val SET_OPTIONS = 9
    private const val GET_OPTIONS = 10
    private const val SET_TITLE = 17
    private const val GET_RESULT = 20
    private const val GET_DISPLAY_NAME = 5
}
