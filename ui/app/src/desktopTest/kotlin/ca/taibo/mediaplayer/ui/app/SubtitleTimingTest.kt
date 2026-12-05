package ca.taibo.mediaplayer.ui.app

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleTimingTest {
    @Test
    fun theDelayReadsAsHowMuchEarlierOrLater() {
        assertEquals("On time", subtitleDelayLabel(0))
        assertEquals("0.25 s later", subtitleDelayLabel(250))
        assertEquals("0.5 s earlier", subtitleDelayLabel(-500))
        assertEquals("1 s later", subtitleDelayLabel(1000))
        assertEquals("10 s earlier", subtitleDelayLabel(-10_000))
        assertEquals("1.75 s later", subtitleDelayLabel(1750))
    }
}
