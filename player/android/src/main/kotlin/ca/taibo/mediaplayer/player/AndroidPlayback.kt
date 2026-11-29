package ca.taibo.mediaplayer.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import ca.taibo.mediaplayer.app.AppGraph
import ca.taibo.mediaplayer.app.Playback
import ca.taibo.mediaplayer.app.PlaybackState
import ca.taibo.mediaplayer.app.RepeatMode
import ca.taibo.mediaplayer.library.PlayContext
import ca.taibo.mediaplayer.model.Song
import ca.taibo.mediaplayer.search.MergedSong
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The UI's view of [PlaybackService], through a Media3 controller. */
class AndroidPlayback(context: Context, private val graph: AppGraph) : Playback {
    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()

    init {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            val c = future.get()
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = publish()
                override fun onPlayerError(error: PlaybackException) {
                    _state.value = _state.value.copy(error = error.cause?.message ?: error.message)
                }
            })
            pending.forEach { it(c) }
            pending.clear()
            publish()
        }, MoreExecutors.directExecutor())

        scope.launch {
            while (isActive) {
                if (controller?.isPlaying == true) publish()
                delay(500)
            }
        }
    }

    private var generation = 0

    override fun play(queue: List<MergedSong>, start: Int, context: PlayContext?) {
        graph.queueSongs.context.value = context
        withController { c -> load(c, queue, start) }
    }

    private fun load(c: MediaController, queue: List<MergedSong>, start: Int) {
        val gen = ++generation
        c.setMediaItems(queue.map { it.primary.toMediaItem(playId(it.key, gen)) }, start, 0)
        c.prepare()
        c.play()
    }

    override fun togglePlay() = withController { if (it.isPlaying) it.pause() else it.play() }
    override fun next() = withController { it.seekToNextMediaItem() }
    override fun previous() = withController { it.seekToPrevious() }
    override fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }
    override fun setShuffle(enabled: Boolean) = withController { it.shuffleModeEnabled = enabled }
    override fun setRepeat(mode: RepeatMode) = withController {
        it.repeatMode = when (mode) {
            RepeatMode.Off -> Player.REPEAT_MODE_OFF
            RepeatMode.All -> Player.REPEAT_MODE_ALL
            RepeatMode.One -> Player.REPEAT_MODE_ONE
        }
    }

    override fun switchSource(option: Int) = withController { c ->
        val item = c.currentMediaItem ?: return@withController
        val index = c.currentMediaItemIndex
        val key = songKeyOf(item.mediaId)
        val position = c.currentPosition
        graph.resolver.prefer(key, option)
        // A fresh media id makes the player resolve the song again, now with the chosen source.
        val id = playId(key, ++generation)
        graph.queueSongs.switchedTo.value = id
        c.replaceMediaItem(index, item.buildUpon().setMediaId(id).setUri(songUri(id)).build())
        c.seekTo(index, position)
    }

    private fun withController(action: (MediaController) -> Unit) {
        controller?.let(action) ?: pending.add(action)
    }

    private fun publish() {
        val c = controller ?: return
        val queue = (0 until c.mediaItemCount).map { i ->
            val item = c.getMediaItemAt(i)
            graph.queueSongs[songKeyOf(item.mediaId)]?.primary ?: Song(
                id = item.mediaId,
                title = item.mediaMetadata.title?.toString() ?: "Unknown",
                artist = item.mediaMetadata.artist?.toString(),
                album = item.mediaMetadata.albumTitle?.toString(),
            )
        }
        _state.value = PlaybackState(
            queue = queue,
            index = c.currentMediaItemIndex,
            isPlaying = c.isPlaying,
            isBuffering = c.playbackState == Player.STATE_BUFFERING,
            positionMs = c.currentPosition,
            bufferedMs = c.bufferedPosition,
            durationMs = c.duration.takeIf { it > 0 } ?: queue.getOrNull(c.currentMediaItemIndex)?.durationMs ?: 0,
            shuffle = c.shuffleModeEnabled,
            repeat = when (c.repeatMode) {
                Player.REPEAT_MODE_ALL -> RepeatMode.All
                Player.REPEAT_MODE_ONE -> RepeatMode.One
                else -> RepeatMode.Off
            },
            context = graph.queueSongs.context.value,
            error = c.playerError?.let { it.cause?.message ?: it.message },
        )
    }
}
