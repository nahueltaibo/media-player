package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryActionsTest {
    private val library = openMediaLibrary(null)
    private val track = Track(MediaId("local:track:1"), "Song", null, null, null, null)

    private fun TestScope.actions() = LibraryActions(library, this, now = { 9L }, StandardTestDispatcher(testScheduler))

    @Test
    fun aLikeIsWrittenWithTheClock() = runTest {
        library.upsert(track, 0)
        actions().setLiked(track.id, true).join()
        assertTrue(library.isLiked(track.id).first())
        actions().setLiked(track.id, false).join()
        assertFalse(library.isLiked(track.id).first())
    }

    @Test
    fun aPlaylistIsNamedTrimmedAndFilled() = runTest {
        library.upsert(track, 0)
        actions().createPlaylist("  Mix ", listOf(track.id)).join()
        val playlist = library.playlists().first().single()
        assertEquals("Mix", playlist.name)
        assertEquals(listOf(track.id), library.playlistTracks(playlist.id).first().map { it.id })
        actions().deletePlaylist(playlist.id).join()
        assertTrue(library.playlists().first().isEmpty())
    }

    @Test
    fun aSeasonIsMarkedWatchedInOneWrite() = runTest {
        val ids = listOf(MediaId("local:ep:1"), MediaId("local:ep:2"))
        actions().setPlayed(ids, true).join()
        assertEquals(listOf(true, true), ids.map { library.progress(it)?.played })
        assertEquals(9L, library.progress(ids[0])?.updatedAtMs)
    }
}
