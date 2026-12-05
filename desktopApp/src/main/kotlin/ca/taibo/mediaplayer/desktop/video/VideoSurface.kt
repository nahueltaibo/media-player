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
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import ca.taibo.mediaplayer.model.profile
import ca.taibo.mediaplayer.playback.VideoPlayback

/**
 * The video's picture, drawn from mpv's frames. While it shows, the window goes full screen,
 * as the phone turns landscape, and comes back when the video closes.
 */
@Composable
fun VideoSurface(session: MpvVideoSession, window: WindowState, keys: VideoKeys) {
    val renderer by session.renderer.collectAsState()
    DisposableEffect(window) {
        val placement = window.placement
        window.placement = WindowPlacement.Fullscreen
        keys.attach(session, window)
        onDispose {
            keys.detach()
            window.placement = placement
        }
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
    private var window: WindowState? = null

    internal fun attach(video: VideoPlayback, window: WindowState) {
        this.video = video
        this.window = window
    }

    internal fun detach() {
        video = null
        window = null
    }

    fun handle(event: KeyEvent): Boolean {
        val video = video ?: return false
        val window = window ?: return false
        if (event.type != KeyEventType.KeyDown) return false
        val state = video.state.value
        val profile = state.item?.profile ?: return false
        when (event.key) {
            Key.Spacebar, Key.K, Key.MediaPlayPause -> video.playPause()
            Key.DirectionLeft, Key.J -> video.seekTo(state.positionMs - profile.skipBackMs)
            Key.DirectionRight, Key.L -> video.seekTo(state.positionMs + profile.skipForwardMs)
            Key.F, Key.F11 -> window.placement =
                if (window.placement == WindowPlacement.Fullscreen) WindowPlacement.Maximized else WindowPlacement.Fullscreen
            Key.Escape -> {
                if (window.placement != WindowPlacement.Fullscreen) return false
                window.placement = WindowPlacement.Maximized
            }
            else -> return false
        }
        return true
    }
}
