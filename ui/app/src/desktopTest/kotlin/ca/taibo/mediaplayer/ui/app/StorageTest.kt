package ca.taibo.mediaplayer.ui.app

import ca.taibo.mediaplayer.db.StoredFile
import ca.taibo.mediaplayer.model.Album
import ca.taibo.mediaplayer.model.CatalogItem
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.model.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class StorageTest {
    private val album = Album(MediaId("local:album:a"), "Demo Album", null, null)
    private val show = Show(MediaId("local:show:s"), "Demo Show")
    private val movie = Movie(MediaId("local:movie:m"), "Demo Movie")
    private val tracks = (1..3).map { Track(MediaId("local:track:$it"), "Song $it", null, null, album.id, album.title) }
    private val episodes = (1..2).map { Episode(MediaId("local:episode:$it"), "Episode $it", show.id, 1, it) }
    private val streamed = Track(MediaId("mb:track:x"), "Streamed", null, null, null, null)
    private val items: Map<MediaId, CatalogItem> = (listOf(album, show, movie, streamed) + tracks + episodes).associateBy { it.id }

    private fun file(item: CatalogItem, folder: String?, bytes: Long) = StoredFile(item.id, "/${item.id.value}", folder, bytes)

    @Test
    fun files_roll_up_to_what_a_person_deletes_biggest_first_downloads_last() {
        val files = tracks.map { file(it, "/music", 10) } +
            episodes.map { file(it, "/watch", 100) } +
            file(movie, "/watch", 150) +
            file(streamed, null, 500) +
            StoredFile(MediaId("local:track:gone"), "/gone", "/music", 999)

        val groups = storageGroups(files, items::get)

        assertEquals(listOf("/watch", "/music", null), groups.map { it.folder })
        assertEquals(listOf(show to 2, movie to 1), groups[0].entries.map { it.item to it.files })
        assertEquals(350L, groups[0].bytes)
        assertEquals(listOf(StorageEntry(album, 3, 30)), groups[1].entries)
        // A download with no album stays itself.
        assertEquals(listOf(StorageEntry(streamed, 1, 500)), groups[2].entries)
    }
}
