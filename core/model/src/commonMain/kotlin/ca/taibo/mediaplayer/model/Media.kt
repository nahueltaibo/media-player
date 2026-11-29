package ca.taibo.mediaplayer.model

import kotlin.jvm.JvmInline

/** The four kinds of media the app plays. Each has its own tab behaviour and [PlaybackProfile]. */
enum class MediaKind { Music, Video, Podcast, Audiobook }

/**
 * A catalog entry's identity, stable across scans and syncs.
 *
 * Ids are namespaced by where they came from, such as `mb:<mbid>`, `tmdb:movie:603` or
 * `local:<hash of path>`, so the same work found twice can be merged later.
 */
@JvmInline
value class MediaId(val value: String) {
    init {
        require(value.isNotBlank()) { "A media id can't be blank" }
    }

    override fun toString() = value
}

/** Anything the library lists: artists, shows and podcasts as well as what plays. */
sealed interface CatalogItem {
    val id: MediaId
    val title: String
    val artworkUrl: String?
}

/** Something the player can play from start to end. */
sealed interface Playable : CatalogItem {
    val kind: MediaKind
    val durationMs: Long?
}

// Music

data class Artist(
    override val id: MediaId,
    override val title: String,
    override val artworkUrl: String? = null,
) : CatalogItem

data class Album(
    override val id: MediaId,
    override val title: String,
    val artistId: MediaId?,
    val artistName: String?,
    val year: Int? = null,
    override val artworkUrl: String? = null,
) : CatalogItem

data class Track(
    override val id: MediaId,
    override val title: String,
    val artistId: MediaId?,
    val artistName: String?,
    val albumId: MediaId?,
    val albumTitle: String?,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val genre: String? = null,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Music
}

// Video

data class Movie(
    override val id: MediaId,
    override val title: String,
    val year: Int? = null,
    val overview: String? = null,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Video
}

data class Show(
    override val id: MediaId,
    override val title: String,
    val year: Int? = null,
    val overview: String? = null,
    override val artworkUrl: String? = null,
) : CatalogItem

data class Season(
    override val id: MediaId,
    val showId: MediaId,
    val number: Int,
    override val title: String = "Season $number",
    override val artworkUrl: String? = null,
) : CatalogItem

data class Episode(
    override val id: MediaId,
    override val title: String,
    val showId: MediaId,
    val seasonNumber: Int,
    val episodeNumber: Int,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Video
}

// Spoken word

data class Podcast(
    override val id: MediaId,
    override val title: String,
    val author: String?,
    val feedUrl: String?,
    override val artworkUrl: String? = null,
) : CatalogItem

data class PodcastEpisode(
    override val id: MediaId,
    override val title: String,
    val podcastId: MediaId,
    val publishedAtMs: Long? = null,
    val enclosureUrl: String? = null,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Podcast
}

/** An audiobook plays as one item; [chapters] are positions inside it, not separate files. */
data class Book(
    override val id: MediaId,
    override val title: String,
    val author: String?,
    val chapters: List<Chapter> = emptyList(),
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Audiobook
}

data class Chapter(val title: String, val startMs: Long)
