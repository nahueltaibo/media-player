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

/** A video file's picture: [height] in lines, HDR or not, and the codec's short name, such as `hevc`. */
data class VideoQuality(val height: Int? = null, val hdr: Boolean = false, val codec: String? = null) {
    /** The usual name for [height]: 4K, 1080p and so on. */
    val resolution: String?
        get() = height?.let {
            when {
                it >= 2000 -> "4K"
                it >= 1000 -> "1080p"
                it >= 700 -> "720p"
                it >= 560 -> "576p"
                else -> "${it}p"
            }
        }

    /** A short string such as `2160p|hdr|hevc`, for storage. */
    fun token(): String = listOfNotNull(height?.let { "${it}p" }, "hdr".takeIf { hdr }, codec).joinToString("|")

    companion object {
        fun parse(token: String?): VideoQuality? {
            val parts = token?.split('|')?.filter { it.isNotBlank() }.orEmpty()
            if (parts.isEmpty()) return null
            fun heightOf(part: String) = if (part.endsWith("p")) part.dropLast(1).toIntOrNull() else null
            val codec = parts.firstOrNull { it != "hdr" && heightOf(it) == null }
            return VideoQuality(parts.firstNotNullOfOrNull(::heightOf), "hdr" in parts, codec)
        }
    }
}

/**
 * What TMDB says about a movie, show, season or episode once matched. [artworkUrl] stays the
 * frame grabbed from the file, the fallback when there is no [posterUrl] or [backdropUrl].
 */
sealed interface VideoItem : CatalogItem {
    val tmdbId: Long?
    val overview: String?

    /** Portrait, 2:3. */
    val posterUrl: String?

    /** Landscape, 16:9: a backdrop, or an episode's still. */
    val backdropUrl: String?

    /** Actors, leads first. */
    val cast: List<String>
}

data class Movie(
    override val id: MediaId,
    override val title: String,
    val year: Int? = null,
    override val overview: String? = null,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
    val quality: VideoQuality? = null,
    override val tmdbId: Long? = null,
    override val posterUrl: String? = null,
    override val backdropUrl: String? = null,
    override val cast: List<String> = emptyList(),
) : Playable, VideoItem {
    override val kind get() = MediaKind.Video
}

data class Show(
    override val id: MediaId,
    override val title: String,
    val year: Int? = null,
    override val overview: String? = null,
    override val artworkUrl: String? = null,
    override val tmdbId: Long? = null,
    override val posterUrl: String? = null,
    override val backdropUrl: String? = null,
    override val cast: List<String> = emptyList(),
) : VideoItem

data class Season(
    override val id: MediaId,
    val showId: MediaId,
    val number: Int,
    override val title: String = "Season $number",
    override val artworkUrl: String? = null,
    override val overview: String? = null,
    override val tmdbId: Long? = null,
    override val posterUrl: String? = null,
    override val backdropUrl: String? = null,
    override val cast: List<String> = emptyList(),
) : VideoItem

data class Episode(
    override val id: MediaId,
    override val title: String,
    val showId: MediaId,
    val seasonNumber: Int,
    val episodeNumber: Int,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
    /** The show's name, so an episode card can say which show it's from. */
    val showTitle: String? = null,
    val quality: VideoQuality? = null,
    override val overview: String? = null,
    override val tmdbId: Long? = null,
    override val posterUrl: String? = null,
    override val backdropUrl: String? = null,
    /** Guest stars. */
    override val cast: List<String> = emptyList(),
) : Playable, VideoItem {
    override val kind get() = MediaKind.Video
}

// Spoken word

data class Podcast(
    override val id: MediaId,
    override val title: String,
    val author: String?,
    val feedUrl: String?,
    override val artworkUrl: String? = null,
    /** The feed's description, as plain text. */
    val overview: String? = null,
) : CatalogItem

data class PodcastEpisode(
    override val id: MediaId,
    override val title: String,
    val podcastId: MediaId,
    val publishedAtMs: Long? = null,
    val enclosureUrl: String? = null,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
    /** The podcast's name, so a row or the lock screen can say which podcast it's from. */
    val podcastTitle: String? = null,
    /** The episode's notes, as plain text. */
    val overview: String? = null,
) : Playable {
    override val kind get() = MediaKind.Podcast
}

/**
 * An audiobook. Its files are [BookPart]s, played in order as one timeline. [chapters] are
 * positions across that whole timeline, not inside one part.
 */
data class Book(
    override val id: MediaId,
    override val title: String,
    val author: String?,
    val chapters: List<Chapter> = emptyList(),
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
    /** A description, as plain text. */
    val overview: String? = null,
) : Playable {
    override val kind get() = MediaKind.Audiobook
}

/**
 * One file of a [Book], [number] from 0 in playing order. Parts stay out of lists: the player
 * queues them, and progress and plays are kept on the book.
 */
data class BookPart(
    override val id: MediaId,
    /** The file's title tag, or its name. */
    override val title: String,
    val bookId: MediaId,
    val bookTitle: String?,
    val author: String?,
    val number: Int,
    override val durationMs: Long? = null,
    override val artworkUrl: String? = null,
) : Playable {
    override val kind get() = MediaKind.Audiobook
}

/** A chapter of a [Book], starting at [startMs] across the whole book. */
data class Chapter(val title: String, val startMs: Long)
