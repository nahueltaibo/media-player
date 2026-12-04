package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.model.MediaId

/**
 * Catalog ids in the library, namespaced by source so they never meet local ones: a catalog
 * id "dz:4938" becomes "dz:artist:4938". A bare id is a MusicBrainz one, as saved albums have.
 * Books come from Open Library, as "ol:work:OL66554W", and their parts follow the work id.
 */
object CatalogIds {
    private val sources = setOf("mb", "dz", "it", OPEN_LIBRARY)

    fun artist(id: String) = media("artist", id)

    fun album(id: String) = media("album", id)

    fun track(albumId: String, trackId: String): MediaId {
        val (source, album) = split(albumId)
        return MediaId("$source:track:$album:${split(trackId).second}")
    }

    /** An Open Library work, by its id there, as `OL66554W`. */
    fun book(workId: String) = MediaId("$OPEN_LIBRARY:work:$workId")

    /** Part [number] of the Open Library work [workId], from 0 in playing order. */
    fun part(workId: String, number: Int) = MediaId("$OPEN_LIBRARY:part:$workId:$number")

    /** The Open Library work id of a [book] id, or null for any other id. */
    fun workId(book: MediaId): String? =
        book.value.removePrefix("$OPEN_LIBRARY:work:").takeIf { it != book.value && it.isNotEmpty() && ':' !in it }

    fun isCatalog(id: MediaId) = id.value.substringBefore(':') in sources

    /** The catalog id an artist or album came from: the reverse of [artist] and [album]. */
    fun catalogId(id: MediaId): String? {
        val parts = id.value.split(':', limit = 3)
        if (parts.size < 3 || parts[0] !in sources) return null
        return if (parts[0] == "mb") parts[2] else "${parts[0]}:${parts[2]}"
    }

    private fun split(id: String) = if (':' in id) id.substringBefore(':') to id.substringAfter(':') else "mb" to id

    private fun media(kind: String, id: String) = split(id).let { (source, raw) -> MediaId("$source:$kind:$raw") }

    private const val OPEN_LIBRARY = "ol"
}
