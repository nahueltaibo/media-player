package ca.taibo.mediaplayer.engine

import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Searches the fast catalogs and MusicBrainz at once. The fast ones answer first, in [fast]
 * order until one finds something; MusicBrainz adds artists they lack if it answers within
 * [graceMs], and stands in alone when they find nothing.
 *
 * Ids carry their source, as "dz:4938"; MusicBrainz ids stay bare, as saved albums use them.
 */
class CombinedCatalog(
    private val fast: List<Pair<String, MusicCatalog>>,
    private val musicBrainz: MusicCatalog?,
    /** Answers [artistPhoto] for MusicBrainz ids, which MusicBrainz itself has no photos for. */
    private val musicBrainzPhotos: MusicCatalog? = null,
    private val graceMs: Long = 1_500,
    /** Answers [similarArtists]: ListenBrainz, keyed by MusicBrainz ids. */
    private val similar: ((String) -> List<SimilarArtist>)? = null,
) : MusicCatalog {
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "catalog").apply { isDaemon = true }
    }

    override fun searchArtists(query: String): List<CatalogArtist> {
        val slow = musicBrainz?.let { mb -> pool.submit<List<CatalogArtist>> { mb.searchArtists(query) } }
        var error: Exception? = null
        val found = fast.firstNotNullOfOrNull { (source, catalog) ->
            try {
                catalog.searchArtists(query).takeIf { it.isNotEmpty() }?.map { it.copy(id = qualify(source, it.id)) }
            } catch (e: CatalogException) {
                error = e
                null
            }
        }
        if (slow == null) return found ?: error?.let { throw it } ?: emptyList()
        if (found != null) {
            val extra = try {
                slow.get(graceMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                emptyList()
            } catch (_: ExecutionException) {
                emptyList()
            }
            val names = found.map { normalized(it.name) }.toSet()
            return found + extra.filter { normalized(it.name) !in names }
        }
        val answer = try {
            slow.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        // Every catalog empty-handed while a fast one failed: the failure is the better answer.
        return answer.ifEmpty { error?.let { throw it } ?: answer }
    }

    override fun cancelSearch() {
        musicBrainz?.cancelSearch()
    }

    override fun artistAlbums(artistId: String): List<CatalogAlbum> {
        val (source, catalog, id) = route(artistId)
        return catalog.artistAlbums(id).map { it.copy(id = qualify(source, it.id)) }
    }

    override fun album(albumId: String): CatalogAlbumDetail {
        val (source, catalog, id) = route(albumId)
        val detail = catalog.album(id)
        return detail.copy(
            id = qualify(source, detail.id),
            artistId = detail.artistId?.let { qualify(source, it) },
            tracks = detail.tracks.map { it.copy(id = qualify(source, it.id)) },
        )
    }

    override fun artistPhoto(artistId: String): String? {
        val (source, catalog, id) = route(artistId)
        return if (source == MUSICBRAINZ) musicBrainzPhotos?.artistPhoto(id) else catalog.artistPhoto(id)
    }

    override fun lookupMusicBrainzArtists(query: String): List<CatalogArtist> =
        musicBrainz?.lookupMusicBrainzArtists(query).orEmpty()

    override fun similarArtists(mbid: String): List<SimilarArtist> = similar?.invoke(mbid).orEmpty()

    private fun route(id: String): Triple<String, MusicCatalog, String> {
        val source = id.substringBefore(':', MUSICBRAINZ)
        val catalog = if (source == MUSICBRAINZ) musicBrainz else fast.firstOrNull { it.first == source }?.second
        return Triple(source, catalog ?: throw CatalogException("That isn't a catalog id."), id.substringAfter(':'))
    }

    private companion object {
        const val MUSICBRAINZ = "mb"

        fun qualify(source: String, id: String) = if (source == MUSICBRAINZ) id else "$source:$id"

        fun normalized(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
    }
}
