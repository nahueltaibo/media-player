package ca.taibo.mediaplayer.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Deletes files in folders picked with the system folder picker. Android has no recycle bin for
 * them, so a delete is for good; the folder needs a persisted write grant.
 */
class SafUserFiles(private val context: Context) : UserFiles {
    override val recycles = false

    override fun canDelete(folder: String) =
        context.contentResolver.persistedUriPermissions.any { it.isWritePermission && sameFolder(it.uri.toString(), folder) }

    override fun delete(folder: String, uri: String): Removal {
        val resolver = context.contentResolver
        val tree = Uri.parse(folder)
        val doc = Uri.parse(uri)
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        // The document ids from the picked folder down to the file, where the provider can say.
        val path = try {
            DocumentsContract.findDocumentPath(resolver, doc)?.path
        } catch (e: FileNotFoundException) {
            return Removal.Deleted
        } catch (e: Exception) {
            null
        }
        val start = path?.indexOf(treeId) ?: -1
        val inside = if (path != null) {
            start >= 0 && start < path.size - 1
        } else {
            // Providers that can't give a path still name children under the folder's id.
            val id = DocumentsContract.getDocumentId(doc)
            DocumentsContract.getTreeDocumentId(doc) == treeId && id != treeId &&
                id.startsWith(if (treeId.endsWith(":") || treeId.endsWith("/")) treeId else "$treeId/")
        }
        if (!inside) throw IOException("${doc.lastPathSegment} isn't inside the folder")
        try {
            if (!DocumentsContract.deleteDocument(resolver, doc)) throw IOException("Couldn't delete ${doc.lastPathSegment}")
        } catch (e: FileNotFoundException) {
            return Removal.Deleted
        }
        if (path != null) {
            // The folders between the picked one and the file, nearest first.
            for (dirId in path.subList(start + 1, path.size - 1).asReversed()) {
                val children = runCatching { children(tree, dirId) }.getOrNull() ?: break
                if (children.any { (name, mime) -> mime == Document.MIME_TYPE_DIR || !isLeftoverName(name) }) break
                val removed = runCatching {
                    DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, dirId))
                }.getOrDefault(false)
                if (!removed) break
            }
        }
        return Removal.Deleted
    }

    private fun children(tree: Uri, dirId: String): List<Pair<String, String>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
        val out = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext()) out += (c.getString(0) ?: "") to (c.getString(1) ?: "")
        } ?: throw IOException("Couldn't list the folder")
        return out
    }
}

/**
 * Whether two picked-folder (tree) URIs name the same folder. The picker can hand back the same
 * folder spelled differently, such as `primary%3AMovies` against `primary:Movies`, so this
 * compares the provider and the folder's document id rather than the text.
 */
fun sameFolder(a: String, b: String): Boolean {
    if (a == b) return true
    val x = Uri.parse(a)
    val y = Uri.parse(b)
    if (x.authority != y.authority) return false
    val idX = runCatching { DocumentsContract.getTreeDocumentId(x) }.getOrNull() ?: return false
    val idY = runCatching { DocumentsContract.getTreeDocumentId(y) }.getOrNull() ?: return false
    return idX == idY
}
