package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.db.SourceStore
import ca.taibo.mediaplayer.streaming.PlaySource
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget

/** Plays videos from the user's server where the engine didn't load, so nothing comes from torrents. */
class ServerVideoResolver(
    library: SourceStore,
    private val sources: SourceResolver,
    /** Whether the user is signed in to a server. */
    private val connected: () -> Boolean,
) : VideoResolver {
    private val files = LibraryVideoResolver(library)

    override val streams get() = connected()

    override fun known(target: VideoTarget): VideoAvailability? = files.known(target)
        ?: TmdbIds.idOf(target)?.let { sources.playable(it) }?.let { if (it is PlaySource.Local) VideoAvailability.Downloaded else VideoAvailability.OnServer }

    override suspend fun resolve(target: VideoTarget): VideoAvailability? {
        files.known(target)?.let { return it }
        val id = TmdbIds.idOf(target) ?: return null
        return if (sources.serverAnswers(id)) VideoAvailability.OnServer else known(target) ?: VideoAvailability.NotFound
    }
}
