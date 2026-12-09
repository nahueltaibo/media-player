package ca.taibo.mediaplayer.ui.app

import kotlin.test.Test
import kotlin.test.assertEquals

class ArtworkSizeTest {
    private val backdrop = "https://image.tmdb.org/t/p/w780/abc.jpg"
    private val still = "https://image.tmdb.org/t/p/w300/s.jpg"
    private val poster = "https://image.tmdb.org/t/p/w342/p.jpg"

    @Test
    fun aSmallBoxKeepsTheStoredSize() {
        assertEquals(backdrop, tmdbSized(backdrop, 600))
        assertEquals(still, tmdbSized(still, 300))
        assertEquals(poster, tmdbSized(poster, 200))
    }

    @Test
    fun aBigBoxAsksForTheNextSizeUp() {
        assertEquals("https://image.tmdb.org/t/p/w1280/abc.jpg", tmdbSized(backdrop, 1080))
        assertEquals("https://image.tmdb.org/t/p/original/abc.jpg", tmdbSized(backdrop, 2400))
        assertEquals("https://image.tmdb.org/t/p/original/s.jpg", tmdbSized(still, 900))
        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", tmdbSized(poster, 450))
    }

    @Test
    fun otherUrlsAreLeftAlone() {
        assertEquals("file:/art/x", tmdbSized("file:/art/x", 2000))
        assertEquals("https://covers.openlibrary.org/b/id/1-L.jpg", tmdbSized("https://covers.openlibrary.org/b/id/1-L.jpg", 2000))
        assertEquals("https://image.tmdb.org/t/p/w185/face.jpg", tmdbSized("https://image.tmdb.org/t/p/w185/face.jpg", 2000))
    }
}
