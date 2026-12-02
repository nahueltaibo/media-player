package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.MediaLibrary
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
}

/** Knows only the library's files: Downloaded for those, nothing for the rest. Blocks on the database. */
class LibraryVideoResolver(private val library: MediaLibrary) : VideoResolver {
    override fun known(target: VideoTarget): VideoAvailability? {
        val item = target.local ?: return null
        return VideoAvailability.Downloaded.takeIf { library.sources(item.id).any { it.source is MediaSource.UserFile } }
    }
}
