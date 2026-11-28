package ca.taibo.mediaplayer.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A song as one source knows it. [id] is only unique within [pluginId]. */
@Serializable
data class Song(
    val id: String,
    val pluginId: String = "",
    val title: String,
    val artist: String? = null,
    val artistId: String? = null,
    val album: String? = null,
    val albumId: String? = null,
    val genre: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val mbid: String? = null,
    val isrc: String? = null,
)

@Serializable
data class Artist(
    val id: String,
    val pluginId: String = "",
    val name: String,
    val artworkUrl: String? = null,
)

@Serializable
data class Album(
    val id: String,
    val pluginId: String = "",
    val title: String,
    val artist: String? = null,
    val year: Int? = null,
    val artworkUrl: String? = null,
)

@Serializable
data class ArtistPage(
    val artist: Artist,
    val topSongs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
)

@Serializable
data class AlbumPage(
    val album: Album,
    val songs: List<Song> = emptyList(),
)

@Serializable
data class CatalogResults(
    val songs: List<Song> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val albums: List<Album> = emptyList(),
)

@Serializable
enum class SearchField {
    @SerialName("any") Any,
    @SerialName("artist") Artist,
    @SerialName("title") Title,
    @SerialName("genre") Genre,
}

@Serializable
data class SearchQuery(val text: String, val field: SearchField = SearchField.Any)

fun Song.matches(query: SearchQuery): Boolean {
    val needle = query.text.trim()
    if (needle.isEmpty()) return true
    fun String?.has() = this?.contains(needle, ignoreCase = true) == true
    return when (query.field) {
        SearchField.Any -> title.has() || artist.has() || album.has() || genre.has()
        SearchField.Artist -> artist.has()
        SearchField.Title -> title.has()
        SearchField.Genre -> genre.has()
    }
}
