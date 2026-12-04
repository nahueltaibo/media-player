package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.MusicCatalog
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.streaming.CatalogIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Saves photos of catalog artists to the library as they appear in it. Artists found only in
 * local files have no catalog id, so they keep showing an album cover instead.
 */
class ArtistPhotos(private val library: MediaLibrary, private val catalog: MusicCatalog) {
    // Each artist is asked about once a run; the catalog's disk cache remembers answers, misses too.
    private val asked = HashSet<MediaId>()

    fun follow(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        library.artistsWithoutCovers().collect { artists ->
            for (artist in artists) {
                if (artist.artworkUrl != null || !asked.add(artist.id)) continue
                val id = CatalogIds.catalogId(artist.id) ?: continue
                val photo = try {
                    catalog.artistPhoto(id)
                } catch (_: CatalogException) {
                    null
                }
                if (photo != null) library.setArtwork(artist.id, photo)
            }
        }
    }
}
