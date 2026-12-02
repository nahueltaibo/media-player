package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.ExternalIds
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.SubtitleDownload
import ca.taibo.mediaplayer.engine.SubtitleHit
import ca.taibo.mediaplayer.engine.SubtitleQuery
import ca.taibo.mediaplayer.engine.SubtitleQuotaException
import ca.taibo.mediaplayer.engine.SubtitleSearch
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Show
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val english = SubtitleHit(65509, "en", "Matrix.1999.1080p", 431, hashMatch = true, hearingImpaired = false, machineTranslated = false)

/** OpenSubtitles as the app sees it, keeping what it was asked. */
private class FakeOpenSubtitles(var remaining: Int = 98, var quotaOut: Boolean = false) : SubtitleSearch {
    val queries = mutableListOf<SubtitleQuery>()
    val downloads = mutableListOf<Pair<Long, String>>()

    override fun search(query: SubtitleQuery): List<SubtitleHit> {
        queries += query
        return listOf(english)
    }

    override fun download(fileId: Long, dest: String): SubtitleDownload {
        if (quotaOut) throw SubtitleQuotaException("Today's subtitle downloads are used up. More in 7 hours.", "7 hours")
        downloads += fileId to dest
        return SubtitleDownload(remaining, "22 hours")
    }
}

/** TMDB knowing The Matrix's and Doctor Who's IMDb ids only. */
private class IdsOnly : VideoCatalog {
    override fun externalIds(kind: VideoKind, id: Long) = when (kind to id) {
        VideoKind.Movie to 603L -> ExternalIds("tt0133093", null)
        VideoKind.Show to 57243L -> ExternalIds("tt0436992", 78804)
        else -> throw CatalogException("The catalog doesn't know that item.")
    }

    override fun searchMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun searchShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun movie(id: Long): MovieDetail = error("not asked")

    override fun show(id: Long): ShowDetail = error("not asked")

    override fun season(showId: Long, number: Int): SeasonDetail = error("not asked")

    override fun trending(kind: VideoKind) = emptyList<VideoHit>()
}

class OnlineSubtitlesTest {
    private val library = openMediaLibrary(null)
    private val service = FakeOpenSubtitles()
    private var forced = false
    private val sampled = mutableListOf<String>()
    private val matrix = Movie(MediaId("local:movie:1"), "The Matrix", year = 1999, tmdbId = 603)

    private fun online(key: String = "key") = OnlineSubtitles(
        library, key, { service }, SubtitleLanguages(library, listOf("es", "en")), { IdsOnly() },
        sample = { path ->
            sampled += path
            FileSample(131_072, ByteArray(0), ByteArray(0))
        },
        hash = { "8e245d9679d31e12" },
        dir = "/data/subtitles", now = { 5 }, forceQuotaOut = { forced },
    )

    private fun withFile(item: Playable, path: String = "content://videos/${item.id.value}.mkv") {
        library.upsert(item, 1)
        library.addSource(item.id, StoredSource(MediaSource.UserFile(path), 10, false, 1))
    }

    @Test
    fun aMovieIsLookedUpByItsFileHashImdbIdAndTitleInTheChosenLanguages() {
        withFile(matrix, "content://videos/matrix.mkv")
        assertEquals(listOf(english), online().search(matrix))
        assertEquals(listOf("content://videos/matrix.mkv"), sampled)
        assertEquals(
            SubtitleQuery("8e245d9679d31e12", "tt0133093", title = "The Matrix", year = 1999, languages = listOf("es", "en")),
            service.queries.single(),
        )
    }

    @Test
    fun anEpisodeIsLookedUpByItsShowsImdbIdAndItsNumbers() {
        val show = Show(MediaId("local:show:1"), "Doctor Who", tmdbId = 57243)
        library.upsert(show, 1)
        val rose = Episode(MediaId("local:episode:1"), "Rose", show.id, 1, 1, showTitle = "Doctor Who")
        library.upsert(rose, 1)
        online().search(rose)
        assertEquals(
            SubtitleQuery(null, "tt0436992", 1, 1, title = "Doctor Who", languages = listOf("es", "en")),
            service.queries.single(),
        )
    }

    @Test
    fun anUnmatchedVideoIsLookedUpByHashAndTitleOnly() {
        val clip = Movie(MediaId("local:movie:2"), "Home Video")
        withFile(clip)
        online().search(clip)
        assertNull(service.queries.single().imdbId)
        assertEquals("8e245d9679d31e12", service.queries.single().fileHash)
    }

    @Test
    fun aDownloadIsKeptAsOneOfTheVideosSubtitles() {
        withFile(matrix)
        val done = online().download(matrix, english)
        assertEquals(98, done.remaining)
        val (id, dest) = service.downloads.single()
        assertEquals(65509L, id)
        assertTrue(dest.startsWith("/data/subtitles/") && dest.endsWith("/65509.en.srt"), dest)
        assertEquals(dest, done.path)
        val kept = library.sources(matrix.id).map { it.source }.filterIsInstance<MediaSource.Subtitle>().single()
        assertEquals(MediaSource.Subtitle(dest, "en", online = true), kept)
        // Each video keeps its downloads in its own folder.
        val other = Movie(MediaId("local:movie:3"), "Other")
        withFile(other)
        assertNotEquals(dest, online().download(other, english).path)
    }

    @Test
    fun aLanguageThatIsntACodeNeverNamesAPath() {
        withFile(matrix)
        val done = online().download(matrix, english.copy(language = "../../files/x"))
        val dest = service.downloads.single().second
        assertEquals(dest, done.path)
        assertTrue(dest.endsWith("/65509.und.srt"), dest)
        assertFalse(".." in dest, dest)
    }

    @Test
    fun aSpentQuotaIsAMessageAndNothingIsKept() {
        withFile(matrix)
        service.quotaOut = true
        val subtitles = online()
        val why = assertFailsWith<SubtitleQuotaException> { subtitles.download(matrix, english) }
        assertEquals("7 hours", why.resetTime)
        assertEquals(why.message, subtitles.quotaOut)
        assertTrue(library.sources(matrix.id).none { it.source is MediaSource.Subtitle })
    }

    @Test
    fun theLastDownloadOfTheDaySaysSo() {
        withFile(matrix)
        service.remaining = 0
        val subtitles = online()
        subtitles.download(matrix, english)
        assertEquals("That was today's last subtitle download. More in 22 hours.", subtitles.quotaOut)
    }

    @Test
    fun debugBuildsCanActAsIfTheQuotaWereOut() {
        withFile(matrix)
        forced = true
        assertFailsWith<SubtitleQuotaException> { online().download(matrix, english) }
        assertTrue(service.downloads.isEmpty())
    }

    @Test
    fun withoutAKeyItIsOff() {
        val subtitles = online(key = "")
        assertFalse(subtitles.available)
        assertFailsWith<CatalogException> { subtitles.search(matrix) }
    }
}
