package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.NextItem
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.PlaybackProfile
import ca.taibo.mediaplayer.model.profile

/** Says when to ready the next episode: once per item, as it passes [fraction] of its length. */
class PrefetchTrigger(private val fraction: Double = 0.8) {
    private var fired: MediaId? = null

    /** True the first time [item] reaches [fraction]; false before and after. */
    fun passed(item: Playable, positionMs: Long, durationMs: Long?): Boolean {
        if (fired == item.id || durationMs == null || durationMs <= 0) return false
        if (positionMs < durationMs * fraction) return false
        fired = item.id
        return true
    }
}

/** What an ending episode shows for the one after it. */
sealed interface UpNext {
    /** Nothing: not near the end, a movie, or the show's last episode. */
    data object Hidden : UpNext

    /** The plain Next episode button, as autoplay is off or the countdown was cancelled. */
    data object Button : UpNext

    /** The card, [secondsLeft] before the next episode plays. */
    data class Counting(val secondsLeft: Int) : UpNext

    /** The countdown ran out: the next episode plays now. */
    data object Due : UpNext
}

/**
 * The countdown on an ending episode's card. In the last [windowMs] it counts [seconds] while the
 * video plays or has ended, then says [UpNext.Due]. Leaving that window starts it over.
 */
class UpNextCountdown(
    private val seconds: Int = PlaybackProfile.COUNTDOWN_SECONDS,
    private val windowMs: Long = WINDOW_MS,
) {
    private var countedMs = 0L
    private var lastAtMs: Long? = null
    private var cancelled = false

    /** Stops the countdown: the episode plays to its last frame and stays there. */
    fun cancel() {
        cancelled = true
    }

    /** Where things stand at [nowMs] for [item], [state] being the player's. */
    fun update(item: Playable, hasNext: Boolean, autoplay: Boolean, state: VideoState, nowMs: Long): UpNext {
        if (!hasNext || item.profile.nextAfter(item) != NextItem.Countdown || state.item?.id != item.id) return UpNext.Hidden
        val duration = state.durationMs ?: item.durationMs
        val nearEnd = state.ended || (duration != null && state.positionMs > 0 && duration - state.positionMs <= windowMs)
        if (!nearEnd) {
            countedMs = 0
            lastAtMs = null
            cancelled = false
            return UpNext.Hidden
        }
        if (!autoplay || cancelled) return UpNext.Button
        // A pause holds the countdown.
        val last = lastAtMs
        if (last != null && (state.playing || state.ended)) countedMs += nowMs - last
        lastAtMs = nowMs
        val leftMs = seconds * 1_000L - countedMs
        return if (leftMs <= 0) UpNext.Due else UpNext.Counting(((leftMs + 999) / 1_000).toInt())
    }

    companion object {
        /** The card shows in an episode's last 30 s. */
        const val WINDOW_MS = 30_000L
    }
}
