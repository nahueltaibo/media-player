package ca.taibo.mediaplayer.library

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import ca.taibo.mediaplayer.model.SearchField
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class LibraryTest {
    private var clock = 1_000L

    private val files = listOf(
        ScannedFile("/m/coltrane/blue.flac", "Blue Train", "John Coltrane", "Blue Train", "Jazz", 643_000, 40_000_000),
        ScannedFile("/m/davis/so-what.mp3", "So What", "Miles Davis", "Kind of Blue", "Jazz", 562_000, 9_000_000),
    )

    private fun library() = Library(desktopLibraryDriver(null), { files }, { clock++ })

    @Test
    fun scansSearchesAndKeepsDownloadsAcrossRescans() = runBlocking {
        val library = library()
        library.addFolder("/m")
        library.rescan()
        assertEquals(listOf("So What"), library.search(SearchQuery("miles", SearchField.Artist)).map { it.title })
        library.register("/dl/x.mp3", 5_000_000, Song("t", "remote", "Downloaded", "Band"))
        library.rescan()
        assertEquals(3, library.songs.first().size)
        assertEquals(listOf("/dl/x.mp3"), library.downloads().map { it.path })
    }

    @Test
    fun historyCountsPlaysForDownloads() = runBlocking {
        val library = library()
        library.register("/dl/x.mp3", 5_000_000, Song("t", "remote", "Downloaded", "Band"))
        val song = library.songs.first().single()
        repeat(3) { library.recordPlay(song) }
        assertEquals(3, library.downloads().single().plays)
        assertEquals(listOf("Downloaded"), library.recentlyPlayed().first().map { it.title })
    }

    @Test
    fun mostPlayedRanksByPlayCount() = runBlocking {
        val library = library()
        val a = Song("a", "remote", "A")
        val b = Song("b", "remote", "B")
        val c = Song("c", "remote", "C")
        repeat(2) { library.recordPlay(a) }
        repeat(3) { library.recordPlay(b) }
        repeat(3) { library.recordPlay(c) }
        // C ties B on count, but was played last.
        assertEquals(listOf("C" to 3L, "B" to 3L, "A" to 2L), library.mostPlayed(10).first().map { it.song.title to it.plays })
    }

    @Test
    fun recentItemsGroupPlaysByWhereTheyStarted() = runBlocking {
        val library = library()
        val road = PlayContext.playlist(7, "Road trip")
        library.recordPlay(Song("a", "remote", "A"), road)
        library.recordPlay(Song("b", "remote", "B"), road)
        library.recordPlay(Song("c", "remote", "C"))
        library.recordPlay(Song("d", "remote", "D"), PlayContext("Search results"))
        val recent = library.recentItems(10).first()
        assertEquals(
            listOf(RecentItem.Played(Song("d", "remote", "D")), RecentItem.Played(Song("c", "remote", "C")), RecentItem.From(road, Song("b", "remote", "B"))),
            recent,
        )
    }

    @Test
    fun likedSongsComeAndGo() = runBlocking {
        val library = library()
        val a = Song("a", "remote", "A")
        val b = Song("b", "remote", "B")
        library.setLiked(a, true)
        library.setLiked(b, true)
        library.setLiked(a, true)
        assertEquals(setOf("remote:a", "remote:b"), library.likedKeys.first())
        library.setLiked(a, false)
        assertEquals(listOf("B"), library.likedSongs.first().map { it.title })
    }

    @Test
    fun downloadsAreListedWithTheirSize() = runBlocking {
        val library = library()
        library.addFolder("/m")
        library.rescan()
        library.register("/dl/x.mp3", 5_000_000, Song("x", "remote", "X"))
        library.register("/dl/y.mp3", 3_000_000, Song("y", "remote", "Y"))
        assertEquals(listOf("Y", "X"), library.downloadedSongs.first().map { it.title })
        assertEquals(8_000_000, library.downloadedBytes.first())
    }

    @Test
    fun upgradesADatabaseFromBeforeLikes() = runBlocking {
        val file = Files.createTempDirectory("lib").resolve("library.db").toFile()
        JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}").use { old ->
            versionOneSchema.forEach { old.execute(null, it, 0) }
            old.execute(null, "INSERT INTO play(song_key, song_json, played_at) VALUES ('remote:a', '{\"id\":\"a\",\"pluginId\":\"remote\",\"title\":\"A\"}', 1)", 0)
        }
        val library = Library(desktopLibraryDriver(file), { files }, { clock++ })
        library.setLiked(Song("a", "remote", "A"), true)
        assertEquals(listOf("A"), library.likedSongs.first().map { it.title })
        assertEquals(listOf("A"), library.mostPlayed().first().map { it.song.title })
    }

    private val versionOneSchema = listOf(
        "CREATE TABLE folder (uri TEXT NOT NULL PRIMARY KEY)",
        "CREATE TABLE track (uri TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, artist TEXT, album TEXT, genre TEXT, duration_ms INTEGER, " +
            "size_bytes INTEGER NOT NULL DEFAULT 0, origin TEXT NOT NULL, added_at INTEGER NOT NULL, mbid TEXT, isrc TEXT)",
        "CREATE TABLE play (song_key TEXT NOT NULL, song_json TEXT NOT NULL, played_at INTEGER NOT NULL)",
        "CREATE TABLE playlist (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, created_at INTEGER NOT NULL)",
        "CREATE TABLE playlist_item (playlist_id INTEGER NOT NULL REFERENCES playlist(id) ON DELETE CASCADE, position INTEGER NOT NULL, song_json TEXT NOT NULL)",
    )

    @Test
    fun playlistsKeepOrder() = runBlocking {
        val library = library()
        val id = library.createPlaylist("Road trip")
        val a = Song("a", "remote", "A")
        val b = Song("b", "remote", "B")
        val c = Song("c", "remote", "C")
        library.addToPlaylist(id, listOf(a, b, c))
        library.movePlaylistItem(id, 2, 0)
        library.removeFromPlaylist(id, 1)
        assertEquals(listOf("C", "B"), library.playlistSongs(id).first().map { it.title })
        assertEquals(2, library.playlists.first().single().songs)
    }
}
