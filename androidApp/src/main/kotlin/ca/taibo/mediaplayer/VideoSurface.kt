package ca.taibo.mediaplayer

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import ca.taibo.mediaplayer.player.VideoSession

/**
 * The video's picture. Controls are drawn by the shared video screen, so the view shows none.
 * While it's on screen the activity turns landscape, hides the system bars and keeps the screen
 * on, except while a cast device plays the video: then it shows no picture and the screen may sleep.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun VideoSurface(session: VideoSession) {
    val player by session.player.collectAsState()
    val state by session.state.collectAsState()
    val casting = state.castingTo != null
    val activity = LocalContext.current as Activity
    DisposableEffect(activity) {
        val window = activity.window
        val orientation = activity.requestedOrientation
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = orientation
        }
    }
    DisposableEffect(activity, casting) {
        val window = activity.window
        if (!casting) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // The video screen draws "Playing on" over black instead.
    if (casting) return
    AndroidView(
        factory = { context ->
            PlayerView(context).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        },
        update = { it.player = player },
        onRelease = { it.player = null },
        modifier = Modifier.fillMaxSize(),
    )
}
