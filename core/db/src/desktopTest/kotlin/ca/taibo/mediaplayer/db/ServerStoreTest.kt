package ca.taibo.mediaplayer.db

import ca.taibo.mediaplayer.model.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerStoreTest {
    private val library = openMediaLibrary(null)

    @Test
    fun each_save_replaces_the_last() {
        val matrix = ServerItem(MediaId("tmdb:movie:603"), "a1", "The Matrix", 1999, "http://nas:8096/p.jpg", 5)
        val episode = ServerItem(MediaId("tmdb:episode:20:1:2"), "b2", "", null, null, 6)
        library.saveServerItems(listOf(matrix, episode))
        assertEquals(setOf(matrix, episode), library.serverItems().toSet())

        library.saveServerItems(listOf(episode))
        assertEquals(listOf(episode), library.serverItems())

        library.saveServerItems(emptyList())
        assertEquals(emptyList(), library.serverItems())
    }
}
