package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable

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
