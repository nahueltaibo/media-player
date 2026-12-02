package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.StoredTorrent
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TorrentSubtitlesTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val files = FakeFiles()
    private val sources = SourceResolver(library, engine, files) { 1_000L }
    private val subtitles = TorrentSubtitles(library, engine, sources)
    private val episode = TmdbIds.episode(1396, 1, 2)
    private val torrent = TorrentInfo(
        "hash1", "Show.S01E02.1080p",
        listOf(
            TorrentFileInfo(0, "Show.S01E02.1080p/Show.S01E02.1080p.mkv", 1_000_000_000, audio = false, video = true),
            TorrentFileInfo(1, "Show.S01E02.1080p/Subs/2_English.srt", 50_000, audio = false, video = false),
            TorrentFileInfo(2, "Show.S01E02.1080p/Subs/3_English.forced.srt", 2_000, audio = false, video = false),
        ),
    )
    private val english = TorrentSubtitle(1, "Show.S01E02.1080p/Subs/2_English.srt", "en", forced = false, sdh = false)
    private val forced = TorrentSubtitle(2, "Show.S01E02.1080p/Subs/3_English.forced.srt", "en", forced = true, sdh = false)

    private fun streamed() {
        engine.torrentsByLink["magnet:show"] = torrent
        engine.subtitleFiles["hash1" to 0] = listOf(english, forced)
        library.saveTorrent(StoredTorrent("hash1", "magnet:show", torrent.name), 1)
        library.addSource(episode, StoredSource(MediaSource.TorrentFile("hash1", 0), 1_000_000_000, pinned = false, addedAtMs = 1))
    }

    @Test
    fun aStreamedEpisodeGetsItsTorrentsSubtitlesLabelledByLanguageAndForced() = runTest {
        streamed()

        val got = subtitles.forVideo(episode)

        assertEquals(
            listOf(
                StreamSubtitle("http://127.0.0.1:1/s/hash1/1", "torrent:${english.path}", "en", "Torrent", forced = false, vtt = false),
                StreamSubtitle("http://127.0.0.1:1/s/hash1/2", "torrent:${forced.path}", "en", "Forced", forced = true, vtt = false),
            ),
            got,
        )
        assertTrue("hash1" in engine.added, "the torrent is added to fetch them")
    }

    @Test
    fun aSubtitleThatNeverDownloadsIsLeftOut() = runTest {
        streamed()
        engine.stalledSubtitles += 1

        assertEquals(listOf("Forced"), subtitles.forVideo(episode).map { it.label })
    }

    @Test
    fun aVideoInTheUsersFoldersOrACachedOneWithoutItsTorrentGetsNone() = runTest {
        streamed()
        files.files["/cache/ep.mkv"] = 1
        library.addSource(episode, StoredSource(MediaSource.CachedFile("/cache/ep.mkv"), 1, pinned = false, addedAtMs = 2))
        assertTrue(subtitles.forVideo(episode).isEmpty())
        assertTrue(engine.added.isEmpty(), "a cached video doesn't add its torrent back for subtitles")
        engine.open("magnet:show", 1)
        assertEquals(2, subtitles.forVideo(episode).size)

        val local = TmdbIds.movie(603)
        library.addSource(local, StoredSource(MediaSource.UserFile("/videos/matrix.mkv"), 1, pinned = false, addedAtMs = 1))
        library.addSource(local, StoredSource(MediaSource.TorrentFile("hash1", 0), 1, pinned = false, addedAtMs = 1))
        assertTrue(subtitles.forVideo(local).isEmpty())
        assertFalse(subtitles.forVideo(TmdbIds.movie(1)).isNotEmpty())
    }

    @Test
    fun labelsNameFlagsOrTheFileWhenNoLanguageIsGiven() {
        assertEquals("SDH", torrentSubtitleLabel(english.copy(sdh = true)))
        assertEquals("Forced, SDH", torrentSubtitleLabel(forced.copy(sdh = true)))
        assertEquals("commentary", torrentSubtitleLabel(english.copy(path = "Extras/commentary.srt", language = null)))
        assertEquals("vtt", streamSubtitle(english, "u", vtt = true).let { if (it.vtt) "vtt" else "srt" })
    }
}
