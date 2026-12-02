package ca.taibo.mediaplayer.player

import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleEntriesTest {
    private val downloaded = MediaSource.Subtitle("/data/subtitles/ep.en.srt", "en", online = true)
    private val english = StreamSubtitle("http://127.0.0.1:1/s/4?t=x", "torrent:Subs/2_English.srt", "en", "Torrent", false, false, preferred = true)
    private val forced = StreamSubtitle("http://127.0.0.1:1/s/5?t=x", "torrent:Subs/3_English.forced.vtt", "en", "Forced", true, true)

    @Test
    fun aReloadListsDownloadedAndTorrentSubtitlesTogether() {
        val entries = subtitleEntries(listOf(downloaded), listOf(english, forced), shown = null)

        assertEquals(listOf(downloaded.path, english.id, forced.id), entries.map { it.id })
        assertEquals(listOf("Online", "Torrent", "Forced"), entries.map { it.label })
        assertEquals(listOf(false, true, false), entries.map { it.shown }, "the preferred torrent subtitle shows")
        assertEquals(listOf(false, false, true), entries.map { it.forced })
        assertEquals(listOf(false, false, true), entries.map { it.vtt })
        assertEquals(english.url, entries[1].uri)
    }

    @Test
    fun aSubtitleJustDownloadedShowsInsteadOfThePreferredOne() {
        val entries = subtitleEntries(listOf(downloaded), listOf(english), shown = downloaded.path)

        assertEquals(listOf(true, false), entries.map { it.shown })
    }

    @Test
    fun tracksMatchByIdBeforeByFile() {
        val ids = listOf("12", "1:/data/subtitles/ep.en.srt", "2", null)

        assertEquals(2, matchTrack(ids, "2"))
        assertEquals(1, matchTrack(ids, "/data/subtitles/ep.en.srt"))
        assertNull(matchTrack(ids, "torrent:gone.srt"))
    }
}
