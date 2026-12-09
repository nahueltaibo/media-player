package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.StoredTorrent
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.library.DesktopUserFiles
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.TmdbIds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadFoldersTest {
    private val dir = Files.createTempDirectory("downloads").toFile()
    private val library: MediaLibrary = openMediaLibrary(null)
    private val album = MediaId("mb:album:a1")
    private val track = Track(MediaId("mb:track:t1"), "Come / Together?", null, "The Beatles", album, "Abbey Road", trackNumber = 1)

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun TestScope.downloads() =
        DownloadFolders(library, DesktopUserFiles(trash = null), this, now = { 0L }, io = StandardTestDispatcher(testScheduler))

    private fun folder(name: String, kind: FolderKind): File = dir.resolve(name).apply {
        mkdirs()
        library.addFolder(path, kind, 0L) { _, _ -> false }
    }

    /** A finished download where the engine leaves it. */
    private fun engineFile(name: String): File = dir.resolve("engine").resolve(name).apply {
        parentFile.mkdirs()
        writeText("bytes")
    }

    private fun keptTrack() {
        library.upsert(Album(album, "Abbey Road", null, "The Beatles"), 0L)
        library.upsert(track, 0L)
        library.setKept(OfflineKey.album(album), true, 0L)
    }

    @Test
    fun a_kept_track_is_saved_into_the_music_folder_as_the_users_own_file() = runTest {
        val music = folder("Music", FolderKind.Music)
        keptTrack()
        val saved = engineFile("01 Come Together.flac")

        assertTrue(downloads().offer(track.id, saved.path) { _, _ -> error("no fallback") })
        advanceUntilIdle()

        val file = music.resolve("The Beatles/Abbey Road/01 - Come Together.flac")
        assertTrue(file.isFile)
        assertFalse(saved.exists())
        assertEquals(listOf<MediaSource>(MediaSource.UserFile(file.path)), library.sources(track.id).map { it.source })
        assertEquals(music.path, library.folderOf(file.path))
    }

    @Test
    fun a_track_that_isnt_kept_or_has_no_folder_goes_to_the_cache() = runTest {
        library.upsert(track, 0L)
        val saved = engineFile("song.mp3")
        folder("Music", FolderKind.Music)
        assertFalse(downloads().offer(track.id, saved.path) { _, _ -> })

        library.setKept(OfflineKey.item(track.id), true, 0L)
        assertTrue(downloads().target(track.id, saved.path) != null)
        library.removeFolder(dir.resolve("Music").path)
        assertNull(downloads().target(track.id, saved.path))
    }

    @Test
    fun a_kept_movie_goes_into_the_watch_folder_under_its_torrents_name() = runTest {
        val watch = folder("Movies", FolderKind.Watch)
        folder("Music", FolderKind.Music)
        val movie = TmdbIds.movie(603)
        library.saveTorrent(StoredTorrent("abc", "magnet:?xt=urn:btih:abc", "The Matrix (1999) 1080p"), 0L)
        library.addSource(movie, StoredSource(MediaSource.TorrentFile("abc", 0), 100, pinned = false, 0L))
        library.setKept(OfflineKey.item(movie), true, 0L)
        val saved = engineFile("The.Matrix.1999.mkv")

        assertTrue(downloads().offer(movie, saved.path) { _, _ -> })
        advanceUntilIdle()

        assertTrue(watch.resolve("The Matrix (1999) 1080p/The.Matrix.1999.mkv").isFile)
    }

    @Test
    fun a_kept_episode_from_the_cache_is_saved_under_its_shows_name() = runTest {
        val watch = folder("Shows", FolderKind.Watch)
        val episode = TmdbIds.episode(1399, 1, 3)
        library.upsert(Episode(episode, "Lord Snow", TmdbIds.show(1399), 1, 3, showTitle = "Game of Thrones"), 0L)
        library.setKept(OfflineKey.item(episode), true, 0L)
        val cached = engineFile("tmdb_episode_1399_1_3.mkv")
        library.addSource(episode, StoredSource(MediaSource.CachedFile(cached.path), cached.length(), pinned = true, 0L))

        downloads().moveCached()

        assertTrue(watch.resolve("Game of Thrones/Season 1/Game of Thrones - S01E03 - Lord Snow.mkv").isFile)
    }

    @Test
    fun a_save_that_fails_hands_the_file_back() = runTest {
        val music = folder("Music", FolderKind.Music)
        keptTrack()
        val handedBack = mutableListOf<String>()
        // The engine's file went missing, as when the cache was cleared mid-save.
        val gone = dir.resolve("engine/gone.mp3").path

        assertTrue(downloads().offer(track.id, gone) { _, path -> handedBack += path })
        advanceUntilIdle()

        assertEquals(listOf(gone), handedBack)
        assertTrue(library.sources(track.id).isEmpty())
        assertFalse(music.resolve("The Beatles").exists())
    }

    @Test
    fun kept_downloads_already_in_the_cache_move_into_the_folder() = runTest {
        val music = folder("Music", FolderKind.Music)
        keptTrack()
        val cached = engineFile("mb_track_t1.mp3")
        library.addSource(track.id, StoredSource(MediaSource.CachedFile(cached.path), cached.length(), pinned = false, 0L))

        downloads().moveCached()

        val file = music.resolve("The Beatles/Abbey Road/01 - Come Together.mp3")
        assertTrue(file.isFile)
        assertFalse(cached.exists())
        assertEquals(listOf<MediaSource>(MediaSource.UserFile(file.path)), library.sources(track.id).map { it.source })
    }

    @Test
    fun a_name_already_taken_gets_a_number() = runTest {
        val music = folder("Music", FolderKind.Music)
        keptTrack()
        music.resolve("The Beatles/Abbey Road").mkdirs()
        music.resolve("The Beatles/Abbey Road/01 - Come Together.mp3").writeText("mine")

        downloads().offer(track.id, engineFile("x.mp3").path) { _, _ -> }
        advanceUntilIdle()

        assertEquals("mine", music.resolve("The Beatles/Abbey Road/01 - Come Together.mp3").readText())
        assertTrue(music.resolve("The Beatles/Abbey Road/01 - Come Together (2).mp3").isFile)
    }
}
