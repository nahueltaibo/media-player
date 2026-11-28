package ca.taibo.mediaplayer.library

import ca.taibo.mediaplayer.model.SearchField
import ca.taibo.mediaplayer.model.SearchQuery
import ca.taibo.mediaplayer.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
