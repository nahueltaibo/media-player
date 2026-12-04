package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.Chapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BookTimelineTest {
    // Three 20 s parts; the second holds two chapters.
    private val timeline = BookTimeline(
        listOf(20_000, 20_000, 20_000),
        listOf(Chapter("One", 0), Chapter("Two A", 20_000), Chapter("Two B", 30_000), Chapter("Three", 40_000)),
    )

    @Test
    fun bookPositionsMapToPartsAndBack() {
        assertEquals(60_000, timeline.durationMs)
        assertEquals(PartPosition(0, 0), timeline.locate(0))
        assertEquals(PartPosition(0, 19_999), timeline.locate(19_999))
        assertEquals(PartPosition(1, 0), timeline.locate(20_000))
        assertEquals(PartPosition(2, 5_000), timeline.locate(45_000))
        assertEquals(PartPosition(2, 20_000), timeline.locate(99_000))
        assertEquals(PartPosition(0, 0), timeline.locate(-5))
        assertEquals(45_000, timeline.bookPosition(2, 5_000))
    }

    @Test
    fun chaptersAreFoundByPosition() {
        assertEquals(0, timeline.chapterAt(0))
        assertEquals(1, timeline.chapterAt(25_000))
        assertEquals(2, timeline.chapterAt(30_000))
        assertEquals(3, timeline.chapterAt(60_000))
        assertEquals(30_000, timeline.chapterEnd(1))
        assertEquals(60_000, timeline.chapterEnd(3))
        assertEquals(-1, BookTimeline(listOf(1_000), emptyList()).chapterAt(0))
    }

    @Test
    fun chaptersEndingAtAPartEndAreTold() {
        assertTrue(timeline.endsAtPartEnd(0))
        assertFalse(timeline.endsAtPartEnd(1))
        assertTrue(timeline.endsAtPartEnd(2))
        assertTrue(timeline.endsAtPartEnd(3))
    }
}
