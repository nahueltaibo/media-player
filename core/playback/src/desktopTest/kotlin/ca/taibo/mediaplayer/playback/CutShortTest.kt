package ca.taibo.mediaplayer.playback

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CutShortTest {
    @Test
    fun onlyAnEndFarFromTheVideosLengthIsACutOff() {
        assertTrue(cutShort(10 * 60_000, 90 * 60_000))
        assertFalse(cutShort(90 * 60_000 - 20_000, 90 * 60_000))
        assertFalse(cutShort(90 * 60_000 + 500, 90 * 60_000))
        assertFalse(cutShort(10 * 60_000, null))
    }
}
