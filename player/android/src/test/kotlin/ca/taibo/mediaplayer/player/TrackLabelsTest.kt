package ca.taibo.mediaplayer.player

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackLabelsTest {
    @Test
    fun unnamedTracksAreNumberedWithinTheirType() {
        assertEquals(listOf("Track 1"), trackLabels(listOf(null to null), "Track"))
        assertEquals(
            listOf("English", "Track 2", "Spanish · Commentary"),
            trackLabels(listOf("English" to null, null to null, "Spanish" to "Commentary"), "Track"),
        )
        assertEquals(listOf("English · File", "Subtitles 2"), trackLabels(listOf("English" to "File", null to null), "Subtitles"))
    }
}
