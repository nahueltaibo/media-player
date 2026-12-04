package ca.taibo.mediaplayer.player

import android.util.Log
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.playback.isSpoken

/**
 * How the service plays one item: podcasts and books at their own speed, as speech, with skip
 * silence when it's on and 15 s / 30 s skip buttons; music at 1x with none of that.
 */
data class ItemPlayback(val speed: Float, val speech: Boolean, val skipSilence: Boolean, val skipButtons: Boolean) {
    companion object {
        val Music = ItemPlayback(1f, speech = false, skipSilence = false, skipButtons = false)

        /** For [item] as it starts, queued at [speed], with the skip silence switch at [skipSilence]. */
        fun of(item: Playable?, speed: Float?, skipSilence: Boolean): ItemPlayback =
            if (item == null || !item.isSpoken) Music else ItemPlayback(speed?.takeIf { it > 0f } ?: 1f, true, skipSilence, true)
    }
}

/**
 * The `Listen` log tag, on debug builds only: QA checks what it says against
 * `adb shell dumpsys media_session`, which reports state, speed and position on its own. The app
 * logs the sleep timer through it too.
 */
object ListenLog {
    @Volatile
    var enabled = false

    fun log(message: String) {
        if (enabled) Log.d("Listen", message)
    }
}
