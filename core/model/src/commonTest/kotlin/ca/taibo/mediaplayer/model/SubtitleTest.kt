package ca.taibo.mediaplayer.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleTest {
    @Test
    fun theLanguageComesFromTheFileName() {
        assertEquals("en", MediaSource.Subtitle("/videos/clip.en.srt").language)
        assertEquals("pt-BR", MediaSource.Subtitle("/videos/clip.pt-BR.forced.srt").language)
        assertEquals("spa", MediaSource.Subtitle("/videos/The.Matrix.1999.spa.vtt").language)
        assertEquals(
            "es",
            MediaSource.Subtitle("content://com.android.externalstorage.documents/tree/primary%3AVideos/document/primary%3AVideos%2Fclip.es.srt").language,
        )
        assertNull(MediaSource.Subtitle("/videos/clip.srt").language)
        assertNull(MediaSource.Subtitle("/videos/The.Matrix.1999.srt").language)
    }
}
