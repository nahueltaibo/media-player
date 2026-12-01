package ca.taibo.mediaplayer.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MediaFilesTest {
    @Test
    fun theExtensionDecidesBeforeTheMimeType() {
        assertEquals(MediaFileType.Audio, mediaTypeOf("song.m4a", "video/mp4"))
        assertEquals(MediaFileType.Video, mediaTypeOf("clip.MKV", "application/octet-stream"))
        assertEquals(MediaFileType.Video, mediaTypeOf("clip.ts", "video/mp2t"))
        assertEquals(MediaFileType.Audio, mediaTypeOf("song", "audio/mpeg"))
        assertNull(mediaTypeOf("clip.srt", "application/x-subrip"))
        assertNull(mediaTypeOf("cover.jpg", "image/jpeg"))
    }

    @Test
    fun sidecarsShareTheVideosName() {
        val names = listOf("clip.mkv", "clip.srt", "clip.en.srt", "clip.es.forced.vtt", "clip2.srt", "other.en.srt", "clip.nfo")
        assertEquals(listOf("clip.en.srt", "clip.es.forced.vtt", "clip.srt"), sidecarsOf("clip.mkv", names))
    }
}
