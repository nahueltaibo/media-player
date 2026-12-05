package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.VideoMatch
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogKeyException
import ca.taibo.mediaplayer.engine.CatalogSupersededException
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.ExternalIds
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.SeasonSummary
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Show
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hit(id: Long, kind: VideoKind, title: String, year: Int? = null) =
    VideoHit(id, kind, title, null, year, null, "https://p/$id.jpg", null)

private class Tmdb : VideoCatalog {
    var down = false
    var badKey = false
    var superseded = false
    var hang: CountDownLatch? = null
    var trendingDown = mutableSetOf<VideoKind>()
    val results = mutableListOf<VideoHit>()
    val trends = mutableMapOf<VideoKind, List<VideoHit>>()

    private fun call() {
        if (superseded) throw CatalogSupersededException()
        if (down) throw CatalogException("The video catalog didn't answer. Check the connection.")
        if (badKey) throw CatalogKeyException("TMDB refused the key. Check it in Settings.")
    }

    override fun searchVideos(query: String): List<VideoHit> {
        hang?.await()
        call()
        return results
    }

    override fun searchMovies(query: String, year: Int?) = error("one search only")

    override fun searchShows(query: String, year: Int?) = error("one search only")

    override fun lookupMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun movie(id: Long): MovieDetail {
        call()
        return MovieDetail(id, "Movie $id", null, 2019, "Plot", null, null, 120, emptyList(), emptyList(), null)
    }

    override fun show(id: Long): ShowDetail {
        call()
        val seasons = listOf(SeasonSummary(0, "Specials", 9, null, null, null)) +
            (1..5).map { SeasonSummary(it, "Season $it", if (it == 5) 16 else 13, 2007 + it, null, null) }
        return ShowDetail(id, "Breaking Bad", null, 2008, "Plot", null, null, emptyList(), emptyList(), null, seasons)
    }

    override fun season(showId: Long, number: Int): SeasonDetail {
        call()
        val episodes = (1..3).map { EpisodeDetail(it.toLong(), number, it, "Episode $it", null, "https://s/$it.jpg", null, 47, emptyList()) }
        return SeasonDetail(number.toLong(), number, "Season $number", null, null, episodes)
    }

    override fun trending(kind: VideoKind): List<VideoHit> {
        call()
        if (kind in trendingDown) throw CatalogException("down")
        return trends[kind].orEmpty()
    }

    override fun externalIds(kind: VideoKind, id: Long) = ExternalIds(null, null)
}

/** The final results of a search. */
private suspend fun WatchBrowse.searched(query: String) = search(query).last()

class WatchBrowseTest {
    private val library = openMediaLibrary(null)
    private val tmdb = Tmdb()
    private var hasKey = true
    private val keyReports = mutableListOf<Boolean>()
    private val browse = WatchBrowse(library, { tmdb.takeIf { hasKey } }, onKey = { keyReports += it })

    private fun localShow(id: String, title: String, tmdbId: Long?): Show {
        val show = Show(MediaId(id), title)
        library.upsert(show, 1)
        tmdbId?.let { library.saveVideoMatch(show.id, VideoMatch(it, title), 1) }
        return show
    }

    private fun localMovie(id: String, title: String, tmdbId: Long?): Movie {
        val movie = Movie(MediaId(id), title)
        library.upsert(movie, 1)
        tmdbId?.let { library.saveVideoMatch(movie.id, VideoMatch(it, title), 1) }
        return movie
    }

    @Test
    fun libraryResultsComeFirstAndTmdbDuplicatesAreDropped() = runBlocking<Unit> {
        localShow("local:show:bb", "Breaking Bad", 1396)
        tmdb.results += listOf(
            hit(1396, VideoKind.Show, "Breaking Bad", 2008),
            hit(559969, VideoKind.Movie, "El Camino: A Breaking Bad Movie", 2019),
            // A movie and a show may share an id; only the kind and id together name one.
            hit(1396, VideoKind.Movie, "Some Movie"),
        )

        val results = browse.searched("breaking bad")

        assertNull(results.catalogError)
        assertEquals(3, results.entries.size)
        val first = assertIs<WatchEntry.Local>(results.entries[0])
        assertEquals(MediaId("local:show:bb"), first.item.id)
        assertEquals(
            listOf(559969L to VideoKind.Movie, 1396L to VideoKind.Movie),
            results.entries.drop(1).map { (it as WatchEntry.Catalog).hit.let { h -> h.id to h.kind } },
        )
    }

    @Test
    fun aHitTheLibraryOwnsUnderAnotherTitleOpensTheLibrarysCopy() = runBlocking<Unit> {
        localMovie("local:movie:x", "El Camino", 559969)
        tmdb.results += listOf(hit(1, VideoKind.Show, "Other"), hit(559969, VideoKind.Movie, "El Camino: A Breaking Bad Movie"))

        val entries = browse.searched("breaking bad").entries

        assertEquals(MediaId("local:movie:x"), (entries[0] as WatchEntry.Local).item.id)
        assertIs<WatchEntry.Catalog>(entries[1])
    }

    @Test
    fun withoutTmdbSearchStillFindsTheLibrary() = runBlocking<Unit> {
        localShow("local:show:bb", "Breaking Bad", null)
        localMovie("local:movie:other", "Heat", null)
        tmdb.down = true

        val offline = browse.searched("breaking")

        assertEquals(listOf("Breaking Bad"), offline.entries.map { it.title })
        assertTrue(offline.catalogError!!.contains("connection"))

        hasKey = false
        val noKey = browse.searched("breaking")
        assertEquals(listOf("Breaking Bad"), noKey.entries.map { it.title })
        assertNull(noKey.catalogError)
        assertTrue(noKey.noKey)
        assertFalse(offline.noKey)
    }

    @Test
    fun libraryResultsShowWhileTmdbHangs() = runBlocking<Unit> {
        localShow("local:show:bb", "Breaking Bad", null)
        tmdb.results += hit(1396, VideoKind.Show, "Breaking Bad", 2008)
        val hang = CountDownLatch(1)
        tmdb.hang = hang
        val seen = Channel<WatchResults>(Channel.UNLIMITED)
        val search = launch(Dispatchers.IO) { browse.search("breaking").collect { seen.send(it) } }
        try {
            val first = withTimeout(5_000) { seen.receive() }
            assertTrue(first.pending)
            assertEquals(listOf("Breaking Bad"), first.entries.map { it.title })
        } finally {
            hang.countDown()
        }
        val last = withTimeout(5_000) { seen.receive() }
        assertEquals(false, last.pending)
        assertIs<WatchEntry.Catalog>(last.entries.last())
        search.join()
    }

    @Test
    fun aRefusedKeyIsReportedAndTheLibraryStillAnswers() = runBlocking<Unit> {
        localShow("local:show:bb", "Breaking Bad", null)
        tmdb.badKey = true
        val refused = browse.searched("breaking")
        assertEquals(listOf("Breaking Bad"), refused.entries.map { it.title })
        assertTrue(refused.catalogError!!.contains("key"))
        assertEquals(listOf(false), keyReports)

        tmdb.badKey = false
        browse.searched("breaking")
        assertEquals(listOf(false, true), keyReports)
    }

    @Test
    fun anEpisodeMatchStandsForItsShow() = runBlocking<Unit> {
        val show = localShow("local:show:bb", "Breaking Bad", null)
        library.upsert(Episode(MediaId("local:ep:1"), "Pilot", show.id, 1, 1, showTitle = "Breaking Bad"), 1)
        hasKey = false

        assertEquals(listOf(show.id), browse.searched("pilot").entries.map { (it as WatchEntry.Local).item.id })
    }

    @Test
    fun aSupersededSearchIsNotAnError() {
        tmdb.superseded = true
        assertFailsWith<CatalogSupersededException> { runBlocking { browse.searched("breaking") } }
    }

    @Test
    fun trendingTakesTurnsAndPointsAtTheLibrary() = runBlocking<Unit> {
        localMovie("local:movie:m1", "M1", 10)
        tmdb.trends[VideoKind.Movie] = listOf(hit(10, VideoKind.Movie, "M1"), hit(11, VideoKind.Movie, "M2"), hit(12, VideoKind.Movie, "M3"))
        tmdb.trends[VideoKind.Show] = listOf(hit(20, VideoKind.Show, "S1"))

        val trending = browse.trending()

        assertEquals(listOf("M1", "S1", "M2", "M3"), trending.map { it.title })
        assertIs<WatchEntry.Local>(trending[0])
        assertEquals("https://p/20.jpg", trending[1].posterUrl)
    }

    @Test
    fun trendingKeepsOneListWhenTheOtherFailsAndThrowsWhenBothDo() = runBlocking<Unit> {
        tmdb.trends[VideoKind.Show] = listOf(hit(20, VideoKind.Show, "S1"))
        tmdb.trendingDown += VideoKind.Movie
        assertEquals(listOf("S1"), browse.trending().map { it.title })

        tmdb.trendingDown += VideoKind.Show
        assertFailsWith<CatalogException> { browse.trending() }
        hasKey = false
        assertTrue(browse.trending().isEmpty())
    }

    @Test
    fun aCatalogShowPageFindsTheLibrarysShow() = runBlocking<Unit> {
        val show = localShow("local:show:bb", "Breaking Bad", 1396)

        val page = browse.show(1396)
        assertEquals(show.id, page.local?.id)
        assertEquals(listOf(1, 2, 3, 4, 5, 0), WatchBrowse.seasonNumbers(emptyList(), page.detail))
        assertNull(browse.show(1).local)
        assertNull(browse.movie(1396).local)
    }

    @Test
    fun aSeasonListsTmdbEpisodesWithTheLibrarysFiles() = runBlocking<Unit> {
        val showId = MediaId("local:show:bb")
        val two = Episode(MediaId("local:ep:2"), "Cat's in the Bag", showId, 1, 2, overview = "From the file's match")
        val nine = Episode(MediaId("local:ep:9"), "Bonus", showId, 1, 9, durationMs = 600_000)

        val rows = WatchBrowse.seasonEntries(listOf(nine, two), browse.season(1396, 1))

        assertEquals(listOf(1, 2, 3, 9), rows.map { it.number })
        assertEquals(listOf(null, two, null, nine), rows.map { it.local })
        assertEquals("Episode 2", rows[1].title)
        assertEquals("https://s/2.jpg", rows[1].stillUrl)
        assertEquals(10, rows[3].runtimeMin)
        // TMDB's season has no plots here, so the library's fills in.
        assertEquals("From the file's match", rows[1].overview)
        val copy = Episode(MediaId("local:ep:2b"), "Cat's in the Bag", showId, 1, 2)
        assertEquals(2, WatchBrowse.seasonEntries(listOf(two, copy), browse.season(1396, 1)).count { it.local != null })
        // Without TMDB the library's episodes still list.
        assertEquals(listOf(two, nine), WatchBrowse.seasonEntries(listOf(nine, two), null).map { it.local })
    }

    @Test
    fun seasonsJoinTheLibrarysAndTmdbsWithSpecialsLast() = runBlocking<Unit> {
        assertEquals(listOf(1, 2, 3, 4, 5, 7, 0), WatchBrowse.seasonNumbers(listOf(7, 0, 2), browse.show(1396).detail))
        assertEquals(listOf(2), WatchBrowse.seasonNumbers(listOf(2), null))
    }

    @Test
    fun onlyLibraryFilesAreDownloaded() {
        val movie = localMovie("local:movie:m", "M", 5)
        val resolver = LibraryVideoResolver(library)
        assertNull(resolver.known(VideoTarget(5, movie)))
        library.addSource(movie.id, StoredSource(MediaSource.UserFile("file:///m.mkv"), 1, pinned = false, addedAtMs = 1))
        assertEquals(VideoAvailability.Downloaded, resolver.known(VideoTarget(5, movie)))
        assertNull(resolver.known(VideoTarget(6, null)))
    }
}
