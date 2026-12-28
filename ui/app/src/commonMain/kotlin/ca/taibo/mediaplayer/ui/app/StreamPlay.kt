package ca.taibo.mediaplayer.ui.app

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.taibo.mediaplayer.db.ProgressStore
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.playback.VideoProgress
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.video.VideoAvailability
import ca.taibo.mediaplayer.video.VideoResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where Play stands for a video that streams: finding a source, its answer, and the version sheet. */
@Stable
internal class StreamPlay(
    val target: VideoTarget,
    val resolver: VideoResolver,
    private val progress: ProgressStore,
    private val scope: CoroutineScope,
    /** The video the player has open, if any. */
    private val playingId: () -> MediaId?,
    private val open: (Playable, Long) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    var finding by mutableStateOf(false)
        private set

    /** True when the last Play found nothing, for the badge when the resolver saved no answer. */
    var failed by mutableStateOf(false)
        private set

    /** Bumped when a source may have changed, so the badge and versions are read again. */
    var revision by mutableStateOf(0)
    var resumeMs by mutableStateOf<Long?>(null)
        private set
    var hasVersions by mutableStateOf(false)
        private set
    var versionsOpen by mutableStateOf(false)

    // Only this video's own rows re-read their state as its player opens and closes.
    val playing: Boolean get() = playingId()?.let { it == TmdbIds.idOf(target) } == true

    /** Reads where the video stopped and whether it has versions to choose from. */
    suspend fun refresh() {
        val id = TmdbIds.idOf(target) ?: return
        resumeMs = withContext(io) { VideoProgress.resumePoint(progress.progress(id)) }
        // The server's copy plays before any torrent, so picking one would change nothing.
        hasVersions = withContext(io) { resolver.known(target) != VideoAvailability.OnServer && resolver.versions(target).isNotEmpty() }
    }

    /** Finds a source, searching if none is known, then plays [item] from [startMs]; else says it's not available. */
    fun play(startMs: Long, item: () -> Playable) {
        if (finding) return
        scope.launch {
            finding = true
            val found = try {
                withContext(io) { resolver.resolve(target) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                finding = false
            }
            val plays = found?.plays == true
            failed = !plays
            revision++
            if (plays) open(item(), startMs)
        }
    }

    /** The badge: what the resolver knows, else Not available after a Play that found nothing. */
    fun badge(known: VideoAvailability?) = known ?: VideoAvailability.NotFound.takeIf { failed }
}
