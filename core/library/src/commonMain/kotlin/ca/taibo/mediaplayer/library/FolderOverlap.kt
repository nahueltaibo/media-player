package ca.taibo.mediaplayer.library

/**
 * Whether folders [a] and [b] share files: one is the other, or sits inside it. Each folder may
 * belong to one kind only, so an overlapping folder is refused.
 *
 * Android document tree URIs, such as `content://com.android.externalstorage.documents/tree/primary%3AMusic`,
 * compare by authority and decoded document id: `primary:` is a whole volume. Desktop paths compare
 * by their segments, ignoring case on Windows. A tree URI and a path never overlap.
 */
fun foldersOverlap(a: String, b: String): Boolean {
    val x = FolderKey.of(a)
    val y = FolderKey.of(b)
    if (x.root != y.root) return false
    return x.path == y.path || x.contains(y) || y.contains(x)
}

/** A folder as a [root] (authority and volume, or nothing for desktop paths) and a [path] inside it. */
private class FolderKey(val root: String, val path: String, val whole: Boolean) {
    fun contains(other: FolderKey) = whole || other.path.startsWith("$path/")

    companion object {
        fun of(folder: String): FolderKey {
            val tree = Regex("^content://([^/]+)/tree/([^/?#]+)").find(folder)
            if (tree != null) {
                val authority = tree.groupValues[1].lowercase()
                val id = decodePercent(tree.groupValues[2]).trimEnd('/')
                // External storage ids are volume:path; a bare volume: is the whole volume.
                val colon = id.indexOf(':')
                return if (colon >= 0) {
                    val inside = id.substring(colon + 1).trimEnd('/')
                    FolderKey("tree:$authority/${id.substring(0, colon)}", inside, whole = inside.isEmpty())
                } else {
                    FolderKey("tree:$authority", id, whole = false)
                }
            }
            // Windows paths start with a drive or \\server and ignore case; the drive is the root.
            val windows = Regex("^[A-Za-z]:").containsMatchIn(folder) || folder.startsWith("\\\\")
            val path = folder.replace('\\', '/').let { if (windows) it.lowercase() else it }
            val drive = if (windows && path.getOrNull(1) == ':') path.substring(0, 2) else ""
            val inside = path.substring(drive.length).trimEnd('/')
            return FolderKey("path:$drive", inside, whole = inside.isEmpty())
        }

        // Tree URIs escape the document id, as in primary%3AMusic%2FRock.
        private fun decodePercent(s: String): String {
            if ('%' !in s) return s
            val bytes = ArrayList<Byte>(s.length)
            var i = 0
            while (i < s.length) {
                val hex = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
                if (hex != null) {
                    bytes += hex.toByte()
                    i += 3
                } else {
                    s[i].toString().encodeToByteArray().forEach { bytes += it }
                    i++
                }
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
