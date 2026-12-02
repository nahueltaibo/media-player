package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleFilesTest {
    private val library = openMediaLibrary(null)
    private val dir = createTempDirectory("subtitles").toFile()
    private val now = 10 * 60 * 60 * 1000L

    private fun file(folder: String, name: String, modifiedMs: Long = 0) =
        File(dir, "$folder/$name").apply {
            parentFile.mkdirs()
            writeText("1")
            setLastModified(modifiedMs)
        }

    @Test
    fun subtitlesOfRemovedVideosAreDeletedAndListedOnesKept() {
        val movie = Movie(MediaId("local:movie:1"), "Clip")
        library.upsert(movie, 1)
        val listed = file("a", "1.en.srt")
        library.addSource(movie.id, StoredSource(MediaSource.Subtitle(listed.path, "en", online = true), null, false, 1))
        val gone = Movie(MediaId("local:movie:2"), "Gone")
        library.upsert(gone, 1)
        val orphan = file("b", "2.en.srt")
        library.addSource(gone.id, StoredSource(MediaSource.Subtitle(orphan.path, "en", online = true), null, false, 1))
        library.remove(gone.id)
        val fresh = file("c", "3.en.srt", modifiedMs = now - 1000)

        pruneSubtitleFiles(library, dir, now)

        assertTrue(listed.isFile)
        assertFalse(orphan.exists())
        assertFalse(File(dir, "b").exists())
        assertTrue(fresh.isFile)
        assertEquals(setOf(listed.path), library.downloadedSubtitles())
    }
}
