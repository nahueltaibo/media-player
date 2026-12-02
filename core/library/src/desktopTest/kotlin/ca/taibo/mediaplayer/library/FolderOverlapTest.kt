package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.db.AddFolderResult
import ca.taibo.mediaplayer.db.LibraryFolder
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.FolderKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FolderOverlapTest {
    private fun overlap(a: String, b: String) {
        assertTrue(foldersOverlap(a, b), "$a and $b overlap")
        assertTrue(foldersOverlap(b, a), "$b and $a overlap")
    }

    private fun apart(a: String, b: String) {
        assertFalse(foldersOverlap(a, b), "$a and $b are apart")
        assertFalse(foldersOverlap(b, a), "$b and $a are apart")
    }

    private fun tree(id: String, authority: String = "com.android.externalstorage.documents") = "content://$authority/tree/$id"

    @Test
    fun desktopPaths() {
        overlap("/home/me/Music", "/home/me/Music")
        overlap("/home/me/Music", "/home/me/Music/")
        overlap("/home/me/Music", "/home/me/Music/Rock")
        overlap("/home/me", "/home/me/Music/Rock/Live")
        overlap("/", "/home/me/Music")
        apart("/a/music", "/a/music2")
        apart("/a/music", "/a/videos")
        apart("/home/me/Music", "/home/me/music")
    }

    @Test
    fun windowsPathsIgnoreCaseAndSeparators() {
        overlap("C:\\Users\\Me\\Music", "c:/users/me/music/")
        overlap("C:\\Users\\Me", "C:\\Users\\Me\\Music\\Rock")
        overlap("D:\\", "D:\\Movies")
        apart("C:\\Media\\Music", "C:\\Media\\Music2")
        apart("C:\\Music", "D:\\Music")
        overlap("\\\\nas\\share\\Music", "\\\\NAS\\share\\music\\Rock")
        apart("\\\\nas\\share\\Music", "\\\\nas\\share\\Movies")
    }

    @Test
    fun androidTreeUris() {
        overlap(tree("primary%3AMusic"), tree("primary%3AMusic"))
        overlap(tree("primary%3AMusic"), tree("primary%3AMusic%2FRock"))
        overlap(tree("primary%3A"), tree("primary%3AMovies"))
        apart(tree("primary%3AMusic"), tree("primary%3AMusic2"))
        apart(tree("primary%3AMusic%2FRock"), tree("primary%3AMusic%2FRockabilly"))
        // Another volume, such as an SD card, or another provider never overlaps.
        apart(tree("primary%3A"), tree("1234-ABCD%3AMusic"))
        apart(tree("primary%3AMusic"), tree("primary%3AMusic", authority = "com.example.docs"))
        // A tree URI and a desktop path don't share files.
        apart(tree("primary%3AMusic"), "/storage/emulated/0/Music")
    }

    @Test
    fun overlappingFoldersAreRefusedAcrossKinds() {
        for ((first, second) in listOf(FolderKind.Music to FolderKind.Watch, FolderKind.Watch to FolderKind.Music)) {
            val library = openMediaLibrary(null)
            assertEquals(AddFolderResult.Added, library.addFolder(tree("primary%3AMedia"), first, 1, ::foldersOverlap))

            for (uri in listOf(tree("primary%3AMedia"), tree("primary%3AMedia%2FSub"), tree("primary%3A"))) {
                assertEquals(
                    AddFolderResult.Overlaps(tree("primary%3AMedia"), first),
                    library.addFolder(uri, second, 2, ::foldersOverlap),
                    "$uri as $second",
                )
            }
            assertEquals(AddFolderResult.Added, library.addFolder(tree("primary%3AMedia2"), second, 3, ::foldersOverlap))
            assertEquals(
                listOf(LibraryFolder(tree("primary%3AMedia"), first), LibraryFolder(tree("primary%3AMedia2"), second)),
                library.folderList(),
            )
        }
    }
}
