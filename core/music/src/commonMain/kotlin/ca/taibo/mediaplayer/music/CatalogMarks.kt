package ca.taibo.mediaplayer.music

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.engine.CatalogAlbum
import ca.taibo.mediaplayer.engine.CatalogArtist
import ca.taibo.mediaplayer.streaming.CatalogIds

/** What the library already knows about a catalog entry, shown on catalog pages. */
enum class CatalogMark {
    /** The user has it, by id or by artist and title: it plays from the library. */
    InLibrary,

    /** The resolver searched for it and no torrent fit. Opening it searches again once that ages. */
    NotFound,
}

/**
 * Marks catalog search results and artist pages from what is already stored, with no network:
 * catalog pages list every release, and most can't be told apart until the resolver runs.
 * Blocks on the database; call it off the main thread.
 */
class CatalogMarks(private val library: MediaLibrary) {
    /** Artists the user has music by, matched by catalog id or by exact normalized name. */
    fun artists(artists: List<CatalogArtist>): Map<String, CatalogMark> {
        val owned = library.ownedArtists()
        val ids = owned.map { it.first }.toSet()
        val names = owned.map { Discovery.normalized(it.second) }.toSet()
        return artists.filter { CatalogIds.artist(it.id) in ids || Discovery.normalized(it.name) in names }
            .associate { it.id to CatalogMark.InLibrary }
    }

    /** [artistName]'s albums the user has, and those the resolver found no torrent for. */
    fun albums(artistName: String, albums: List<CatalogAlbum>): Map<String, CatalogMark> {
        val owned = library.ownedAlbums().map { (artist, title) -> Discovery.albumKey(artist, title) }.toSet()
        return albums.mapNotNull { album ->
            val id = CatalogIds.album(album.id)
            val finding = library.finding(id)
            val mark = when {
                library.hasPlayableTrack(id) || Discovery.albumKey(artistName, album.title) in owned -> CatalogMark.InLibrary
                // A failed search says nothing about the album, so only a real miss dims it.
                finding != null && !finding.found && !finding.searchFailed -> CatalogMark.NotFound
                else -> null
            }
            mark?.let { album.id to it }
        }.toMap()
    }
}
