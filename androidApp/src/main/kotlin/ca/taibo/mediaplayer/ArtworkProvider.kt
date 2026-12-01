package ca.taibo.mediaplayer

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Serves the cached album covers in [artworkDir], read-only, to other apps such as Android Auto. */
class ArtworkProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Artwork is read-only")
        val dir = artworkDir(context ?: throw FileNotFoundException()).canonicalFile
        val file = File(dir, uri.lastPathSegment ?: throw FileNotFoundException()).canonicalFile
        if (file.parentFile != dir || !file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/*"

    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0

    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    companion object {
        fun artworkDir(context: Context) = File(context.filesDir, "artwork")

        /** A content URI for a cover under [artworkDir]; other URLs pass through. */
        fun share(context: Context, url: String?): Uri? {
            val uri = url?.let(Uri::parse) ?: return null
            if (uri.scheme != "file") return uri
            val file = File(uri.path ?: return null)
            if (file.parentFile?.canonicalFile != artworkDir(context).canonicalFile) return null
            return Uri.Builder().scheme("content").authority("${context.packageName}.artwork").appendPath(file.name).build()
        }
    }
}
