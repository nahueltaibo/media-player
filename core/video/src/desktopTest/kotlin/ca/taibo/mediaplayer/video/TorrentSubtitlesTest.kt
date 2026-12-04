package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.FakeFiles
import ca.taibo.mediaplayer.streaming.FakeStreaming
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.StoredTorrent
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.TorrentSubtitle
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.playback.StreamSubtitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TorrentSubtitlesTest {
    private val library = openMediaLibrary(null)
    private val engine = FakeStreaming()
    private val files = FakeFiles()
    private val sources = SourceResolver(library, engine, files) { 1_000L }
    private var languages = listOf("en")
    private val subtitles = TorrentSubtitles(library, engine, sources, { languages })
    private val episode = TmdbIds.episode(1396, 1, 2)
    private val torrent = TorrentInfo(
        "hash1", "Show.S01E02.1080p",
        listOf(TorrentFileInfo(0, "Show.S01E02.1080p/Show.S01E02.1080p.mkv", 1_000_000_000, audio = false, video = true)),
    )

    private fun sub(index: Int, name: String, language: String?, forced: Boolean = false, sdh: Boolean = false) =
        TorrentSubtitle(index, "Show.S01E02.1080p/Subs/$name", language, forced, sdh)

    private val english = sub(1, "2_English.srt", "en")
    private val forced = sub(2, "3_English.forced.srt", "en", forced = true)
    private val french = sub(3, "4_French.srt", "fr")

    private fun streamed(vararg files: TorrentSubtitle) {
        engine.torrentsByLink["magnet:show"] = torrent
        engine.subtitleFiles["hash1" to 0] = files.toList()
        library.saveTorrent(StoredTorrent("hash1", "magnet:show", torrent.name), 1)
        library.addSource(episode, StoredSource(MediaSource.TorrentFile("hash1", 0), 1_000_000_000, pinned = false, addedAtMs = 1))
    }

    @Test
    fun aStreamedEpisodeGetsItsTorrentsSubtitlesLabelledByLanguageAndForced() = runTest {
        streamed(english, forced)

        val got = subtitles.forVideo(episode).toList()

        assertEquals(
            listOf(
                listOf(
                    StreamSubtitle("http://127.0.0.1:1/s/hash1/1", "torrent:${english.path}", "en", "Torrent", false, false, preferred = true),
                    StreamSubtitle("http://127.0.0.1:1/s/hash1/2", "torrent:${forced.path}", "en", "Forced", true, false),
                ),
            ),
            got,
        )
        assertTrue("hash1" in engine.added, "the torrent is added to fetch them")
        assertEquals(1, engine.cancelledRequests.size, "the request is let go once done")
    }

    @Test
    fun preferredLanguagesArriveBeforeTheRest() = runTest {
        languages = listOf("fr", "en")
        streamed(english, french)

        val got = subtitles.forVideo(episode).toList().map { list -> list.map { it.language } }

        assertEquals(listOf(listOf("fr", "en")), got, "both are preferred, French first")
    }

    @Test
    fun withNoPreferredLanguageTheyAllComeTogetherAndNoneShows() = runTest {
        languages = listOf("es")
        streamed(english, french)

        val got = subtitles.forVideo(episode).toList()

        assertEquals(listOf(listOf("en", "fr")), got.map { l -> l.map { it.language } })
        assertTrue(got.single().none { it.preferred })
    }

    @Test
    fun cancellingTheVideoLetsTheEngineGoAtOnce() = runTest {
        streamed(english)
        engine.blockSubtitles = CountDownLatch(1)
        val job = launch(Dispatchers.Default) { subtitles.forVideo(episode).toList() }
        assertTrue(engine.subtitleStarted.await(5, TimeUnit.SECONDS), "the download started")

        job.cancel()

        withContext(Dispatchers.Default) { withTimeout(5_000) { job.join() } }
        assertEquals(1, engine.cancelledRequests.size, "the engine was told to stop before the download returned")
    }

    @Test
    fun aSubtitleThatNeverDownloadsIsLeftOut() = runTest {
        streamed(english, forced)
        engine.stalledSubtitles += 1

        assertEquals(listOf(listOf("Forced")), subtitles.forVideo(episode).toList().map { l -> l.map { it.label } })
    }

    @Test
    fun aStuckOtherLanguageDoesNotHoldBackThePreferredOne() = runTest {
        streamed(english, french)
        engine.stalledSubtitles += 3

        assertEquals(listOf(listOf("en")), subtitles.forVideo(episode).toList().map { l -> l.map { it.language } })
    }

    @Test
    fun aCachedVideoDoesNotAddItsTorrentBackForSubtitles() = runTest {
        streamed(english)
        files.files["/cache/ep.mkv"] = 1
        library.addSource(episode, StoredSource(MediaSource.CachedFile("/cache/ep.mkv"), 1, pinned = false, addedAtMs = 2))

        assertTrue(subtitles.forVideo(episode).toList().isEmpty())
        assertTrue(engine.added.isEmpty())

        engine.open("magnet:show", 1)
        assertEquals(1, subtitles.forVideo(episode).toList().single().size)
    }

    @Test
    fun aVideoInTheUsersFoldersGetsNone() = runTest {
        streamed(english)
        val local = TmdbIds.movie(603)
        library.addSource(local, StoredSource(MediaSource.UserFile("/videos/matrix.mkv"), 1, pinned = false, addedAtMs = 1))
        library.addSource(local, StoredSource(MediaSource.TorrentFile("hash1", 0), 1, pinned = false, addedAtMs = 1))

        assertTrue(subtitles.forVideo(local).toList().isEmpty())
    }

    @Test
    fun aVideoWithNoTorrentGetsNone() = runTest {
        assertTrue(subtitles.forVideo(TmdbIds.movie(1)).toList().isEmpty())
    }

    @Test
    fun atMostEightAreFetched() = runTest {
        streamed(*Array(20) { sub(it + 1, "$it.srt", "fr") })

        subtitles.forVideo(episode).toList()

        assertEquals(TorrentSubtitles.MAX_FILES, engine.subtitleCalls.size)
    }

    @Test
    fun labelsNameFlagsOrTheFileWhenNoLanguageIsGiven() {
        assertEquals("SDH", torrentSubtitleLabel(english.copy(sdh = true)))
        assertEquals("Forced, SDH", torrentSubtitleLabel(forced.copy(sdh = true)))
        assertEquals("commentary", torrentSubtitleLabel(english.copy(path = "Extras/commentary.srt", language = null)))
    }

    @Test
    fun sameLanguageFilesAreNumbered() {
        val picked = pickSubtitles(listOf(english, sub(5, "5_English.srt", "en"), forced), listOf("en"))

        assertEquals(listOf("Torrent 1", "Torrent 2", "Forced"), picked.map { it.label })
        assertEquals(listOf(true, false, false), picked.map { it.preferred })
    }

    @Test
    fun forcedAndPreferredComeBeforeOtherLanguages() {
        val spanishForced = sub(6, "6_Spanish.forced.srt", "es", forced = true)
        val sdh = sub(7, "7_English.SDH.srt", "en", sdh = true)
        val picked = pickSubtitles(listOf(french, spanishForced, sdh, english), listOf("pt-br", "en"))

        assertEquals(listOf(english, sdh, spanishForced, french), picked.map { it.file })
        assertEquals(listOf(true, true, true, false), picked.map { it.wanted })
    }
}
