package ca.taibo.mediaplayer

import android.content.Context
import androidx.core.net.toUri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import ca.taibo.mediaplayer.cast.SeekableMedia
import ca.taibo.mediaplayer.cast.ServedMedia
import ca.taibo.mediaplayer.cast.mimeOf

/**
 * Opens a music file picked through the system folder picker so the cast server can send it,
 * with its name for the file type. Null for providers that can't seek, which devices need.
 */
fun contentMedia(context: Context, uri: String): Pair<ServedMedia, String?>? {
    val parsed = uri.toUri()
    if (parsed.scheme != "content") return null
    val resolver = context.contentResolver
    val size = resolver.openFileDescriptor(parsed, "r")?.use { it.statSize }?.takeIf { it >= 0 } ?: return null
    val name = resolver.query(parsed, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    val type = resolver.getType(parsed)?.takeIf { it.startsWith("audio/") || it.startsWith("video/") } ?: mimeOf(name)
    val media = SeekableMedia(type, { size }) {
        val fd = resolver.openFileDescriptor(parsed, "r") ?: throw java.io.IOException("the file is gone")
        ParcelFileDescriptor.AutoCloseInputStream(fd).channel
    }
    return media to name
}
