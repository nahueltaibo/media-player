package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
import ca.taibo.mediaplayer.db.TorrentCandidate
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Playable

/** Whether a movie or an episode plays, as its page's badge says. */
enum class VideoAvailability { Downloaded, ReadyToStream, NotFound }

/** A movie, or an episode of a show, by TMDB id where known and by library item where there is one. */
data class VideoTarget(
    val tmdbId: Long?,
    val local: Playable?,
    /** For an episode: its season and number. */
    val season: Int? = null,
    val episode: Int? = null,
)

/**
 * Finds out whether videos play, as [AlbumResolver] does for albums. [known] answers from what
 * is already saved; [preResolve] may search, so pages show [known] first and then its answer.
 */
interface VideoResolver {
    /** Null when nothing is known yet: the page shows no badge. */
    fun known(target: VideoTarget): VideoAvailability?

    suspend fun preResolve(target: VideoTarget): VideoAvailability? = known(target)

    /** True when videos outside the library can play: pages then offer Play for them. */
    val streams: Boolean get() = false

    /** What Play waits on: searches now unless a source is known. Ready or Downloaded means it plays. */
    suspend fun resolve(target: VideoTarget): VideoAvailability? = known(target)

    /** The torrents considered for [target], in the order they are tried. */
    fun versions(target: VideoTarget): List<TorrentCandidate> = emptyList()

    /** Uses the torrent at [link] for [target], as the user picked it. Null on success, else a sentence to show. */
    suspend fun choose(target: VideoTarget, link: String): String? = "Only files on this device play here."

    /** Searches again now, whatever was found before. */
    suspend fun retry(target: VideoTarget): VideoAvailability? = known(target)
}

/** Knows only the library's files: Downloaded for those, nothing for the rest. Blocks on the database. */
class LibraryVideoResolver(private val library: MediaLibrary) : VideoResolver {
    override fun known(target: VideoTarget): VideoAvailability? {
        val item = target.local ?: return null
        return VideoAvailability.Downloaded.takeIf { library.sources(item.id).any { it.source is MediaSource.UserFile } }
    }
}
