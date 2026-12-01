package ca.taibo.mediaplayer.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VideoQualityTest {
    @Test
    fun roundTripsThroughItsToken() {
        val uhd = VideoQuality(2160, hdr = true, codec = "hevc")
        assertEquals("2160p|hdr|hevc", uhd.token())
        assertEquals(uhd, VideoQuality.parse(uhd.token()))
        assertEquals(VideoQuality(codec = "h264"), VideoQuality.parse("h264"))
        assertNull(VideoQuality.parse(""))
        assertNull(VideoQuality.parse(null))
    }

    @Test
    fun namesResolutionsTheUsualWay() {
        assertEquals("4K", VideoQuality(2160).resolution)
        assertEquals("1080p", VideoQuality(1080).resolution)
        assertEquals("1080p", VideoQuality(1036).resolution)
        assertEquals("720p", VideoQuality(720).resolution)
        assertEquals("480p", VideoQuality(480).resolution)
    }
}
