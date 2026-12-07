package ca.taibo.mediaplayer.library

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class FileFolderReaderTest {
    private val root: File = Files.createTempDirectory("books").toFile()
    private val reader = FileFolderReader()

    private fun touch(path: String) = File(root, path).apply { parentFile.mkdirs(); writeBytes(byteArrayOf(0)) }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun theTorrentFolderIsSkipped() {
        touch("song.mp3")
        touch(".torrents/swarm/half.mkv")
        touch(".torrents/Album/done.mp3")
        assertEquals(listOf("song.mp3"), reader.audioFiles(root.path).map { it.name })
    }

    @Test
    fun torrentsGoInTheFirstWritableWatchFolderElseTheFallback() {
        val music = File(root, "Music").apply { mkdirs() }
        val watch = File(root, "Movies").apply { mkdirs() }
        val fallback = File(root, "profile/engine")
        val folders = listOf(
            ca.taibo.mediaplayer.db.LibraryFolder(music.path, ca.taibo.mediaplayer.model.FolderKind.Music),
            ca.taibo.mediaplayer.db.LibraryFolder(watch.path, ca.taibo.mediaplayer.model.FolderKind.Watch),
        )
        assertEquals(File(watch, ".torrents"), torrentDir(folders, fallback))
        assertEquals(true, File(watch, ".torrents").isDirectory)
        assertEquals(File(music, ".torrents"), torrentDir(folders.take(1), fallback))
        assertEquals(fallback, torrentDir(emptyList(), fallback))
        assertEquals(fallback, torrentDir(listOf(ca.taibo.mediaplayer.db.LibraryFolder(File(root, "gone").path, ca.taibo.mediaplayer.model.FolderKind.Watch)), fallback))
    }

    @Test
    fun m4bFilesAreFoundOnlyWhenAskedFor() {
        touch("Dune.m4b")
        touch("song.mp3")
        assertEquals(listOf("song.mp3"), reader.audioFiles(root.path).map { it.name })
        assertEquals(listOf("Dune.m4b", "song.mp3"), reader.audioFiles(root.path, setOf("m4b")).map { it.name }.sorted())
    }

    @Test
    fun videosComeWithTheirSidecarSubtitles() {
        touch("Movies/Dune.2021.mkv")
        touch("Movies/Dune.2021.en.srt")
        touch("Movies/Dune.2021.es.forced.vtt")
        touch("Movies/notes.txt")
        val files = reader.audioFiles(root.path)
        val video = files.single()
        assertEquals("Dune.2021.mkv", video.name)
        assertEquals(true, video.isVideo)
        assertEquals(
            listOf(File(root, "Movies/Dune.2021.en.srt").path, File(root, "Movies/Dune.2021.es.forced.vtt").path),
            video.subtitles,
        )
    }

    @Test
    fun filesKnowTheirFoldersAndBookCover() {
        touch("Herbert/Dune/CD 1/01.mp3")
        touch("Herbert/Dune/front.png")
        touch("Herbert/Messiah/01.mp3")
        touch("Herbert/Messiah/scan.jpg")
        touch("Herbert/Children/01.mp3")
        touch("Herbert/author.jpg")
        val files = reader.audioFiles(root.path).associateBy { it.folders.joinToString("/") }
        assertEquals(setOf("Herbert/Dune/CD 1", "Herbert/Messiah", "Herbert/Children"), files.keys)
        // A part folder takes its book's cover from the folder above.
        assertEquals(File(root, "Herbert/Dune/front.png").path, files.getValue("Herbert/Dune/CD 1").bookCoverUri)
        // Any image will do when none is named cover, folder or front.
        assertEquals(File(root, "Herbert/Messiah/scan.jpg").path, files.getValue("Herbert/Messiah").bookCoverUri)
        // A book folder doesn't take its author folder's picture.
        assertEquals(null, files.getValue("Herbert/Children").bookCoverUri)
    }
}

class SafeFileNameTest {
    @Test
    fun reservedCharactersAndTrailingDotsGo() {
        kotlin.test.assertEquals("AC DC", safeFileName("AC/DC"))
        kotlin.test.assertEquals("What Now", safeFileName("What: Now?..."))
        kotlin.test.assertEquals("Untitled", safeFileName("  ..  "))
        kotlin.test.assertEquals(120, safeFileName("x".repeat(300)).length)
    }
}
