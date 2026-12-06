package ca.taibo.mediaplayer.playback

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleTitleTest {
    @Test
    fun filesAreNamedAndDownloadsSayOnline() {
        assertEquals("Movie (1968).other", subtitleTitle("/videos/Movie (1968).other.srt", online = false))
        assertEquals("Movie.en", subtitleTitle("C:\\Videos\\Movie.en.srt", online = false))
        assertEquals("Online", subtitleTitle("/data/subtitles/ab/1.en.srt", online = true))
        assertEquals("File", subtitleTitle("/videos/.srt", online = false))
    }
}
