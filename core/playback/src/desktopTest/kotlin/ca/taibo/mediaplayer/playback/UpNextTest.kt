package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpNextTest {
    private val show = MediaId("local:show:1")
    private val e1 = Episode(MediaId("local:ep:1"), "One", show, 1, 1)
    private val e2 = Episode(MediaId("local:ep:2"), "Two", show, 1, 2)

    @Test
    fun thePrefetchFiresOnceAt80Percent() {
        val trigger = PrefetchTrigger()
        assertFalse(trigger.passed(e1, 0, null))
        assertFalse(trigger.passed(e1, 79_999, 100_000))
        assertTrue(trigger.passed(e1, 80_000, 100_000))
        assertFalse(trigger.passed(e1, 90_000, 100_000))
        // Seeking back and passing again doesn't fire twice.
        assertFalse(trigger.passed(e1, 10_000, 100_000))
        assertFalse(trigger.passed(e1, 85_000, 100_000))
        // The next item fires on its own.
        assertTrue(trigger.passed(e2, 95_000, 100_000))
    }
}
