package ca.taibo.mediaplayer.app

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.OfflineKey
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.library.DesktopUserFiles
import ca.taibo.mediaplayer.library.Removal
import ca.taibo.mediaplayer.library.UserFiles
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.Artist
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import ca.taibo.mediaplayer.streaming.FileCache
import ca.taibo.mediaplayer.streaming.MediaCache
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaDeleterTest {
    private val dir = Files.createTempDirectory("deleter").toFile()
    private val library: MediaLibrary = openMediaLibrary(null)
    private val cacheDir = dir.resolve("cache").apply { mkdirs() }
    private val cache = MediaCache(library, null, FileCache(cacheDir), now = { 0L })
    private val removedTorrents = mutableListOf<String>()
    private val released = mutableListOf<Set<MediaId>>()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun deleter(files: UserFiles = DesktopUserFiles(trash = null), busy: Set<String> = emptySet()) = MediaDeleter(
        library, files, cache, removeTorrent = { removedTorrents += it }, now = { 0L },
        release = { released += it }, busyTorrents = { busy },
    )

    private fun folder(name: String, kind: FolderKind): File = dir.resolve(name).apply {
        mkdirs()
        library.addFolder(path, kind, 0L) { _, _ -> false }
    }

    /** A file on disk that the library knows as [id]'s, as a scan would leave it. */
    private fun userFile(root: File, relative: String, id: MediaId): File {
        val file = root.resolve(relative).apply {
            parentFile.mkdirs()
            writeText("media")
        }
        library.addSource(id, StoredSource(MediaSource.UserFile(file.path), file.length(), pinned = false, 0L))
        library.saveScannedFile(root.path, ScannedFile(file.path, file.length(), 0L, id))
        return file
    }

    private fun track(n: Int, album: MediaId, artist: MediaId, prefix: String = "local:track") =
        Track(MediaId("$prefix:${album.value}-$n"), "Track $n", artist, "Artist", album, "Album", trackNumber = n)

    @Test
    fun deleting_an_album_deletes_its_files_and_folder_and_drops_it_from_the_library() = runTest {
        val music = folder("Music", FolderKind.Music)
        val artist = MediaId("local:artist:a")
        val album = MediaId("local:album:a")
        library.upsert(Artist(artist, "Artist"), 0L)
        library.upsert(Album(album, "Album", artist, "Artist"), 0L)
        val tracks = (1..2).map { track(it, album, artist).also { t -> library.upsert(t, 0L) } }
        val files = tracks.mapIndexed { i, t -> userFile(music, "Artist/Album/0${i + 1}.mp3", t.id) }
        music.resolve("Artist/Album/cover.jpg").writeText("cover")
        music.resolve("Artist/Other.mp3").writeText("other")

        val plan = deleter().plan(listOf(album))
        assertEquals(tracks.map { it.id }.toSet(), plan.items)
        assertEquals(files.map { it.path }, plan.files.map { it.uri })
        assertTrue(plan.needsAccess.isEmpty())

        val result = deleter().run(plan)

        assertEquals(2, result.files)
        assertTrue(result.failed.isEmpty())
        assertEquals(listOf(tracks.map { it.id }.toSet()), released)
        files.forEach { assertFalse(it.exists()) }
        // The album folder had only its cover left, so it went; the artist folder still holds a song.
        assertFalse(music.resolve("Artist/Album").exists())
        assertTrue(music.resolve("Artist/Other.mp3").exists())
        assertNull(library.item(album))
        assertNull(library.item(artist))
        tracks.forEach { assertNull(library.item(it.id)) }
    }

    @Test
    fun deleting_a_season_deletes_its_episodes_and_their_subtitles_and_keeps_the_rest_of_the_show() = runTest {
        val watch = folder("Watch", FolderKind.Watch)
        val show = MediaId("local:show:s")
        library.upsert(Show(show, "Show"), 0L)
        val season1 = Season(MediaId("local:season:s1"), show, 1)
        library.upsert(season1, 0L)
        library.upsert(Season(MediaId("local:season:s2"), show, 2), 0L)
        val e1 = Episode(MediaId("local:episode:1"), "One", show, 1, 1)
        val e2 = Episode(MediaId("local:episode:2"), "Two", show, 2, 1)
        listOf(e1, e2).forEach { library.upsert(it, 0L) }
        val f1 = userFile(watch, "Show/S01E01.mkv", e1.id)
        val f2 = userFile(watch, "Show/S02E01.mkv", e2.id)
        val subtitle = watch.resolve("Show/S01E01.en.srt").apply { writeText("1") }
        library.setSubtitles(e1.id, listOf(subtitle.path), 0L)

        val result = deleter().run(deleter().plan(listOf(season1.id)))

        assertEquals(1, result.files)
        assertFalse(f1.exists())
        assertFalse(subtitle.exists())
        assertTrue(f2.exists())
        assertNull(library.item(e1.id))
        assertNull(library.item(season1.id))
        assertNotNull(library.item(e2.id))
        assertNotNull(library.item(show))
    }

    @Test
    fun removing_a_download_keeps_the_item_to_stream_and_stops_keeping_its_album() = runTest {
        val artist = MediaId("mb:artist:a")
        val album = MediaId("mb:album:a")
        library.upsert(Album(album, "Album", artist, "Artist"), 0L)
        val downloaded = track(1, album, artist, prefix = "mb:track")
        val streaming = track(2, album, artist, prefix = "mb:track")
        listOf(downloaded, streaming).forEach { library.upsert(it, 0L) }
        val shared = "a".repeat(40)
        val alone = "b".repeat(40)
        library.addSource(downloaded.id, StoredSource(MediaSource.TorrentFile(alone, 0), null, pinned = false, 0L))
        library.addSource(streaming.id, StoredSource(MediaSource.TorrentFile(shared, 1), null, pinned = false, 0L))
        val cached = cacheDir.resolve("one.mp3").apply { writeText("audio") }
        library.addSource(downloaded.id, StoredSource(MediaSource.CachedFile(cached.path), cached.length(), pinned = true, 0L))
        library.setKept(OfflineKey.album(album), true, 0L)

        val plan = deleter().plan(listOf(downloaded.id))
        assertEquals(setOf(alone), plan.torrents)
        assertEquals(listOf(cached.path), plan.downloads.map { it.path })

        val result = deleter().run(plan)

        assertEquals(1, result.downloads)
        assertFalse(cached.exists())
        assertEquals(listOf(alone), removedTorrents)
        assertNotNull(library.item(downloaded.id))
        assertEquals(listOf(MediaSource.TorrentFile(alone, 0)), library.sources(downloaded.id).map { it.source })
        assertFalse(library.isKept(OfflineKey.album(album)).first())
    }

    @Test
    fun a_torrent_another_item_still_streams_from_stays() = runTest {
        val hash = "c".repeat(40)
        val first = MediaId("tmdb:episode:1")
        val second = MediaId("tmdb:episode:2")
        val show = MediaId("tmdb:show:1")
        library.upsert(Episode(first, "One", show, 1, 1), 0L)
        library.upsert(Episode(second, "Two", show, 1, 2), 0L)
        library.addSource(first, StoredSource(MediaSource.TorrentFile(hash, 0), null, pinned = false, 0L))
        library.addSource(second, StoredSource(MediaSource.TorrentFile(hash, 1), null, pinned = false, 0L))

        deleter().run(deleter().plan(listOf(first)))
        assertTrue(removedTorrents.isEmpty())

        // Both gone: nothing needs it any more, unless it is busy for something else.
        deleter(busy = setOf(hash)).run(deleter().plan(listOf(first, second)))
        assertTrue(removedTorrents.isEmpty())
        deleter().run(deleter().plan(listOf(first, second)))
        assertEquals(listOf(hash), removedTorrents)
    }

    @Test
    fun a_kept_tmdb_episode_with_no_library_item_is_removed_and_unkept() = runTest {
        val hash = "d".repeat(40)
        val episode = MediaId("tmdb:episode:7:1:3")
        library.addSource(episode, StoredSource(MediaSource.TorrentFile(hash, 2), null, pinned = false, 0L))
        library.setKept(OfflineKey.item(episode), true, 0L)

        val plan = deleter().plan(listOf(episode))
        assertEquals(setOf(episode), plan.items)
        assertEquals(setOf(hash), plan.torrents)

        deleter().run(plan)
        assertEquals(listOf(hash), removedTorrents)
        assertFalse(library.isKept(OfflineKey.item(episode)).first())
    }

    @Test
    fun files_in_a_folder_without_write_access_are_left_and_reported() = runTest {
        val watch = folder("Watch", FolderKind.Watch)
        val movie = MediaId("local:movie:m")
        library.upsert(Movie(movie, "Movie"), 0L)
        val file = userFile(watch, "Movie.mkv", movie)
        val readOnly = object : UserFiles {
            override val recycles = false
            override fun canDelete(folder: String) = false
            override fun delete(folder: String, uri: String): Removal = error("must not be called")
        }

        val plan = deleter(readOnly).plan(listOf(movie))
        assertEquals(setOf(watch.path), plan.needsAccess)

        val result = deleter(readOnly).run(plan)
        assertEquals(0, result.files)
        assertEquals(1, result.failed.size)
        assertTrue(file.exists())
        assertNotNull(library.item(movie))
    }

    @Test
    fun recycled_files_count_as_recycled() = runTest {
        val watch = folder("Watch", FolderKind.Watch)
        val bin = dir.resolve("bin").apply { mkdirs() }
        val movie = MediaId("local:movie:m")
        library.upsert(Movie(movie, "Movie"), 0L)
        userFile(watch, "Movie (2020)/Movie.mkv", movie)
        watch.resolve("Movie (2020)/movie.nfo").writeText("info")
        val recycling = DesktopUserFiles(trash = { it.renameTo(bin.resolve(it.name)) })

        val result = deleter(recycling).run(deleter(recycling).plan(listOf(movie)))

        assertEquals(1, result.recycled)
        assertTrue(bin.resolve("Movie.mkv").exists())
        // The movie's folder held only its .nfo after, so it went to the bin whole.
        assertTrue(bin.resolve("Movie (2020)/movie.nfo").exists())
        assertFalse(watch.resolve("Movie (2020)").exists())
        assertTrue(watch.exists())
    }

    @Test
    fun a_file_outside_its_folder_is_refused() {
        val watch = folder("Watch", FolderKind.Watch)
        val outside = dir.resolve("elsewhere.mkv").apply { writeText("x") }
        val files = DesktopUserFiles(trash = null)

        assertFailsWith<java.io.IOException> { files.delete(watch.path, outside.path) }
        assertFailsWith<java.io.IOException> { files.delete(watch.path, watch.resolve("../elsewhere.mkv").path) }
        assertFailsWith<java.io.IOException> { files.delete(watch.path, watch.path) }
        assertTrue(outside.exists())
        assertTrue(watch.exists())
    }
}
