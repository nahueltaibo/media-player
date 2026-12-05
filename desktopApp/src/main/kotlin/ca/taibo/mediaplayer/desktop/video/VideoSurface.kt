package ca.taibo.mediaplayer.desktop.video

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.VideoPlayback
import ca.taibo.mediaplayer.ui.app.FullscreenControl

/** The video's picture, drawn from mpv's frames; while it shows, [keys] reach it. */
@Composable
fun VideoSurface(session: MpvVideoSession, fullscreen: FullscreenControl, keys: VideoKeys) {
    val renderer by session.renderer.collectAsState()
    DisposableEffect(session) {
        keys.attach(session, fullscreen)
        onDispose { keys.detach() }
    }
    val r = renderer ?: return
    val frame by r.frames.collectAsState()
    Canvas(Modifier.fillMaxSize().onSizeChanged { r.resize(it.width, it.height) }) {
        val image = frame?.image ?: return@Canvas
        // mpv renders at this size, letterboxed, so the image fills it as it is.
        if (image.isClosed) return@Canvas
        drawIntoCanvas { it.nativeCanvas.drawImage(image, 0f, 0f) }
    }
}

/**
 * Keyboard control of the open video: Space plays and pauses, the arrows skip, F or F11 toggles
 * full screen and Esc leaves it. Fed every key the window gets; it takes only those while a video shows.
 */
class VideoKeys {
    private var video: VideoPlayback? = null
    private var fullscreen: FullscreenControl? = null

    internal fun attach(video: VideoPlayback, fullscreen: FullscreenControl) {
        this.video = video
        this.fullscreen = fullscreen
    }

    internal fun detach() {
        video = null
        fullscreen = null
    }

    fun handle(event: KeyEvent): Boolean {
        val video = video ?: return false
        val fullscreen = fullscreen ?: return false
        if (event.type != KeyEventType.KeyDown) return false
        val state = video.state.value
        val profile = state.item?.profile ?: return false
        when (event.key) {
            Key.Spacebar, Key.K, Key.MediaPlayPause -> video.playPause()
            Key.DirectionLeft, Key.J -> video.seekTo(state.positionMs - profile.skipBackMs)
            Key.DirectionRight, Key.L -> video.seekTo(state.positionMs + profile.skipForwardMs)
            Key.F, Key.F11 -> fullscreen.toggle()
            Key.Escape -> {
                if (!fullscreen.on.value) return false
                fullscreen.exit()
            }
            else -> return false
        }
        return true
    }
}
