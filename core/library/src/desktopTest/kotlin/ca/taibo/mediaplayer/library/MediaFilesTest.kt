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
    fun extraExtensionsAreAudioWhateverTheMimeType() {
        listOf("audio/mp4", "video/mp4", "application/octet-stream").forEach {
            assertEquals(MediaFileType.Audio, mediaTypeOf("book.M4B", it, setOf("m4b")))
        }
        // Elsewhere an .m4b is nothing, whatever the provider calls it.
        listOf("audio/mp4", "video/mp4", "application/octet-stream").forEach {
            assertNull(mediaTypeOf("book.m4b", it), it)
        }
    }

    @Test
    fun sidecarsShareTheVideosName() {
        val names = listOf("clip.mkv", "clip.srt", "clip.en.srt", "clip.es.forced.vtt", "clip2.srt", "other.en.srt", "clip.nfo")
        assertEquals(listOf("clip.en.srt", "clip.es.forced.vtt", "clip.srt"), sidecarsOf("clip.mkv", names))
    }

    @Test
    fun aSidecarGoesToTheLongestMatchingVideo() {
        val names = listOf("Dune.mkv", "Dune.2021.mkv", "Dune.2021.en.srt", "Dune.en.srt")
        assertEquals(listOf("Dune.2021.en.srt"), sidecarsOf("Dune.2021.mkv", names))
        assertEquals(listOf("Dune.en.srt"), sidecarsOf("Dune.mkv", names))
    }

    @Test
    fun sidecarsMatchIgnoringCase() {
        assertEquals(listOf("clip.EN.SRT", "clip.srt"), sidecarsOf("Clip.mkv", listOf("Clip.mkv", "clip.srt", "clip.EN.SRT")))
    }
}
