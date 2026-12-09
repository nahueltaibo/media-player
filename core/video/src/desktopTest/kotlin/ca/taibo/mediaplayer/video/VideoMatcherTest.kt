package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.SecretStore
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.db.PlaybackProgress
import ca.taibo.mediaplayer.db.ScannedFile
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.CastMember
import ca.taibo.mediaplayer.engine.CatalogException
import ca.taibo.mediaplayer.engine.CatalogKeyException
import ca.taibo.mediaplayer.engine.CatalogRefusedException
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
import ca.taibo.mediaplayer.model.FolderKind
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.model.Season
import ca.taibo.mediaplayer.model.Show
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hit(id: Long, kind: VideoKind, title: String, year: Int?) =
    VideoHit(id, kind, title, null, year, "About $title", "https://p/$id.jpg", "https://b/$id.jpg")

/** TMDB as recorded for a few titles, counting what it is asked. */
private class FakeTmdb(var down: Boolean = false, var badKey: Boolean = false) : VideoCatalog {
    val asked = mutableListOf<String>()

    private val movies = listOf(
        hit(603, VideoKind.Movie, "The Matrix", 1999),
        hit(604, VideoKind.Movie, "The Matrix Reloaded", 2003),
        hit(11, VideoKind.Movie, "Star Wars", 1977),
    )
    private val shows = listOf(
        hit(57243, VideoKind.Show, "Doctor Who", 2005),
        hit(121, VideoKind.Show, "Doctor Who", 1963),
        hit(239770, VideoKind.Show, "Doctor Who", 2024),
    )
    private val seasons = mapOf(
        57243L to listOf(SeasonSummary(1, "Series 1", 13, 2005, null, "https://p/s1.jpg"), SeasonSummary(2, "Series 2", 13, 2006, null, null)),
        121L to (1..26).map { SeasonSummary(it, "Season $it", 40, 1963 + it, null, null) },
        239770L to listOf(SeasonSummary(1, "Season 1", 8, 2024, null, null)),
    )

    private fun call(what: String) {
        asked += what
        if (down) throw CatalogException("The video catalog didn't answer. Check the connection.")
        if (badKey) throw CatalogKeyException("TMDB refused the key. Check it in Settings.")
        if ("Poison" in what) throw CatalogRefusedException("Type a title.")
    }

    private fun search(list: List<VideoHit>, query: String, year: Int?) =
        list.filter { query.lowercase() in it.title.lowercase() && (year == null || it.year == year) }

    override fun searchMovies(query: String, year: Int?) = lookupMovies(query, year)

    override fun searchShows(query: String, year: Int?) = lookupShows(query, year)

    override fun lookupMovies(query: String, year: Int?): List<VideoHit> {
        call("movies $query $year")
        return search(movies, query, year)
    }

    override fun lookupShows(query: String, year: Int?): List<VideoHit> {
        call("shows $query $year")
        return search(shows, query, year)
    }

    override fun movie(id: Long): MovieDetail {
        call("movie $id")
        val h = movies.first { it.id == id }
        return MovieDetail(
            id, h.title, null, h.year, h.overview, h.posterUrl, h.backdropUrl, 136, listOf("Action"),
            listOf(CastMember("Keanu Reeves", "Neo", null)), "tt0133093",
        )
    }

    override fun show(id: Long): ShowDetail {
        call("show $id")
        val h = shows.first { it.id == id }
        return ShowDetail(id, h.title, null, h.year, h.overview, h.posterUrl, h.backdropUrl, emptyList(), emptyList(), null, seasons.getValue(id))
    }

    override fun season(showId: Long, number: Int): SeasonDetail {
        call("season $showId $number")
        val episodes = (1..3).map { EpisodeDetail(showId * 100 + it, number, it, "Episode $it of $showId", "Plot $it", "https://s/$it.jpg", null, 45, emptyList()) }
        return SeasonDetail(showId * 10 + number, number, "Series $number", null, "https://p/season$number.jpg", episodes)
    }

    override fun trending(kind: VideoKind) = emptyList<VideoHit>()

    override fun externalIds(kind: VideoKind, id: Long) = ExternalIds(null, null)

    override fun checkKey() = call("check key")
}

class VideoMatcherTest {
    private val library = openMediaLibrary(null)
    private val tmdb = FakeTmdb()
    private var clock = 1_000L
    private val matcher = VideoMatcher(library, { tmdb }, { clock })

    private fun episode(show: Show, season: Int, number: Int) =
        Episode(MediaId("${show.id.value}:$season:$number"), "Episode $number", show.id, season, number, artworkUrl = "file:///frame.jpg")

    @Test
    fun aMovieGetsItsPosterOverviewAndCastAndKeepsItsFrame() = runBlocking {
        val file = Movie(MediaId("local:movie:matrix"), "The Matrix", 1999, artworkUrl = "file:///frames/matrix.jpg")
        library.upsert(file, 1)

        assertEquals(VideoMatcher.Outcome.Done, matcher.matchPending())

        val movie = library.item(file.id) as Movie
        assertEquals(603L, movie.tmdbId)
        assertEquals("https://p/603.jpg", movie.posterUrl)
        assertEquals("About The Matrix", movie.overview)
        assertEquals(listOf("Keanu Reeves"), movie.cast)
        assertEquals("file:///frames/matrix.jpg", movie.artworkUrl)
        tmdb.asked.clear()
        matcher.matchPending()
        assertTrue(tmdb.asked.isEmpty())
    }

    @Test
    fun aDownloadedEpisodeIsListedUnderItsShowWithItsTitleAndStill() = runBlocking {
        val id = TmdbIds.episode(57243, 1, 2)
        val uri = "/videos/tmdb_episode_57243_1_2.mkv"
        library.addFolder("/videos", FolderKind.Watch, 1) { _, _ -> false }
        library.saveScannedFile("/videos", ScannedFile(uri, 100, 1, id))
        library.addSource(id, StoredSource(MediaSource.UserFile(uri), 100, pinned = false, 1))
        library.addSource(id, StoredSource(MediaSource.TorrentFile("abc", 0), 100, pinned = false, 1))
        assertEquals(listOf(id), library.undescribedVideos())

        assertEquals(VideoMatcher.Outcome.Done, matcher.matchPending())

        val show = library.shows().first().single()
        assertEquals(TmdbIds.show(57243), show.id)
        assertEquals("Doctor Who", show.title)
        assertEquals("https://p/57243.jpg", show.posterUrl)
        assertEquals("https://b/57243.jpg", show.backdropUrl)
        assertEquals(listOf(show.id), library.recentlyAddedVideos().first().map { it.id })
        assertEquals(listOf(1), library.seasonsOf(show.id).first().map { it.number })
        val episode = library.episodesOf(show.id).first().single()
        assertEquals(id, episode.id)
        assertEquals("Episode 2 of 57243", episode.title)
        assertEquals(1 to 2, episode.seasonNumber to episode.episodeNumber)
        assertEquals("Doctor Who", episode.showTitle)
        assertEquals("https://s/2.jpg", episode.backdropUrl)
        assertEquals("https://b/57243.jpg", episode.artworkUrl)
        assertTrue(library.undescribedVideos().isEmpty())
        tmdb.asked.clear()
        matcher.matchPending()
        assertTrue(tmdb.asked.isEmpty())

        // Once the file goes, so does what listed it; the torrent stays, to stream it again.
        library.forgetScannedFile(uri)
        library.pruneOrphans()
        assertNull(library.item(id))
        assertTrue(library.shows().first().isEmpty())
        assertNull(library.item(TmdbIds.season(57243, 1)))
        assertEquals(listOf<MediaSource>(MediaSource.TorrentFile("abc", 0)), library.sources(id).map { it.source })
    }

    @Test
    fun aStreamedEpisodeLeftPartWatchedIsInContinueWatchingOnly() = runBlocking {
        val id = TmdbIds.episode(57243, 1, 1)
        library.addSource(id, StoredSource(MediaSource.TorrentFile("abc", 0), 100, pinned = false, 1))
        library.saveProgress(id, PlaybackProgress(300_000, 2_700_000, played = false, updatedAtMs = 5))
        assertEquals(listOf(id), library.undescribedVideos())

        matcher.matchPending()

        val resumed = library.continueWatching().first().single() as Episode
        assertEquals(id, resumed.id)
        assertEquals("Doctor Who", resumed.showTitle)
        assertEquals("Episode 1 of 57243", resumed.title)
        assertEquals("https://s/1.jpg", resumed.backdropUrl)
        // Nothing of it is on the device, so the library's own rows leave it out.
        assertTrue(library.shows().first().isEmpty())
        assertTrue(library.recentlyAddedVideos().first().isEmpty())
        // Nor does its show's page count it as on the device.
        assertTrue(library.episodesOf(TmdbIds.show(57243)).first().isEmpty())

        // Finished, it goes at the next prune; its torrent and progress stay.
        library.setPlayed(id, played = true, nowMs = 10)
        library.pruneOrphans()
        assertNull(library.item(id))
        assertNull(library.item(TmdbIds.show(57243)))
        assertEquals(true, library.videoProgress().first()[id]?.played)
        assertEquals(1, library.sources(id).size)
    }

    @Test
    fun aStreamedMovieLeftPartWatchedIsInContinueWatching() = runBlocking {
        val id = TmdbIds.movie(603)
        library.saveProgress(id, PlaybackProgress(60_000, 8_160_000, played = false, updatedAtMs = 5))

        matcher.matchPending()

        assertEquals(listOf("The Matrix"), library.continueWatching().first().map { it.title })
        assertTrue(library.movies().first().isEmpty())
    }

    @Test
    fun aMovieKeptInTheCacheIsListedByItsTmdbName() = runBlocking {
        val id = TmdbIds.movie(603)
        val cached = MediaSource.CachedFile("/cache/tmdb_movie_603.mkv")
        // A cached file the user didn't ask to keep may be evicted any time, so it isn't listed.
        library.addSource(id, StoredSource(cached, 100, pinned = false, 1))
        assertTrue(library.undescribedVideos().isEmpty())
        library.addSource(id, StoredSource(cached, 100, pinned = true, 1))

        matcher.matchPending()

        val movie = library.movies().first().single()
        assertEquals(id, movie.id)
        assertEquals("The Matrix" to 1999, movie.title to movie.year)
        assertEquals("https://b/603.jpg", movie.backdropUrl)
        library.removeSource(id, cached)
        library.pruneOrphans()
        assertTrue(library.movies().first().isEmpty())
    }

    @Test
    fun aDownloadTmdbCantDescribeYetIsTriedAgainLater() = runBlocking {
        val id = TmdbIds.movie(603)
        library.addSource(id, StoredSource(MediaSource.CachedFile("/cache/m.mkv"), 100, pinned = true, 1))
        tmdb.down = true
        assertEquals(VideoMatcher.Outcome.Unreachable, matcher.matchPending())
        assertNull(library.item(id))
        tmdb.down = false
        matcher.matchPending()
        assertEquals("The Matrix", library.item(id)?.title)
    }

    @Test
    fun aTitleThatOnlyContainsAnotherNeedsTheYear() {
        val star = listOf(hit(11, VideoKind.Movie, "Star Wars", 1977))
        assertEquals(star, VideoMatcher.candidates("Star Wars Episode IV A New Hope", 1977, star))
        assertTrue(VideoMatcher.candidates("Star Wars Episode IV A New Hope", null, star).isEmpty())
        assertTrue(VideoMatcher.candidates("Star Wars", 1990, star).isEmpty())
        assertEquals(star, VideoMatcher.candidates("star wars", 1978, star))
        assertEquals(2, VideoMatcher.fit("Marvels Agents of S H I E L D", hit(1, VideoKind.Show, "Marvel's Agents of S.H.I.E.L.D.", 2013)))
    }

    @Test
    fun unknownTitlesAreMissesAndAreNotAskedAgainSoon() = runBlocking {
        val file = Movie(MediaId("local:movie:home"), "Birthday 2019")
        library.upsert(file, 1)
        assertEquals(VideoMatcher.Outcome.Done, matcher.matchPending())
        assertNull((library.item(file.id) as Movie).tmdbId)
        tmdb.asked.clear()
        matcher.matchPending()
        assertTrue(tmdb.asked.isEmpty())
        clock += VideoMatcher.RETRY_MISSES_MS + 1
        matcher.matchPending()
        assertTrue(tmdb.asked.isNotEmpty())
    }

    @Test
    fun sameNamedShowsAreToldApartByYearAndEpisodeCount() = runBlocking {
        val classic = Show(MediaId("local:show:classic"), "Doctor Who", 1963)
        val revival = Show(MediaId("local:show:revival"), "Doctor Who", 2005)
        // No year: only the 1963 show has a 26th season.
        val bare = Show(MediaId("local:show:bare"), "Doctor Who")
        listOf(classic, revival, bare).forEach { library.upsert(it, 1) }
        listOf(episode(classic, 1, 1), episode(revival, 1, 1), episode(bare, 26, 4)).forEach { library.upsert(it, 1) }

        matcher.matchPending()

        assertEquals(121L, (library.item(classic.id) as Show).tmdbId)
        assertEquals(57243L, (library.item(revival.id) as Show).tmdbId)
        assertEquals(121L, (library.item(bare.id) as Show).tmdbId)
        // The classic and the bare show are one show, listed under the lower id.
        assertEquals(setOf(bare.id, revival.id), library.shows().first().map { it.id }.toSet())
    }

    @Test
    fun whenNoShowFitsTheFirstIsTakenWithoutAskingTwice() = runBlocking {
        val show = Show(MediaId("local:show:x"), "Doctor Who")
        library.upsert(show, 1)
        library.upsert(episode(show, 99, 1), 1)
        library.saveNoVideoMatch(MediaId("${show.id.value}:99:1"), clock)

        matcher.matchPending()

        assertEquals(57243L, (library.item(show.id) as Show).tmdbId)
        assertEquals(listOf("show 57243", "show 121", "show 239770"), tmdb.asked.filter { it.startsWith("show ") })
    }

    @Test
    fun aShowSplitAcrossNamesBecomesOneWithTmdbEpisodes() = runBlocking {
        val dated = Show(MediaId("local:show:a"), "Doctor Who", 2005)
        val bare = Show(MediaId("local:show:b"), "Doctor Who")
        listOf(dated, bare).forEach { library.upsert(it, 1) }
        val e1 = episode(dated, 1, 1)
        val e2 = episode(bare, 1, 2)
        val e9 = episode(bare, 1, 9)
        listOf(e1, e2, e9).forEach { library.upsert(it, 1) }
        library.upsert(Season(MediaId("local:season:a1"), dated.id, 1), 1)
        library.upsert(Season(MediaId("local:season:b1"), bare.id, 1), 1)

        matcher.matchPending()

        val shows = library.shows().first()
        assertEquals(1, shows.size)
        assertEquals("https://p/57243.jpg", shows.single().posterUrl)
        val episodes = library.episodesOf(dated.id).first()
        assertEquals(listOf(e1.id, e2.id, e9.id), episodes.map { it.id })
        assertEquals("Episode 1 of 57243", episodes[0].title)
        assertEquals("https://s/1.jpg", episodes[0].backdropUrl)
        assertEquals("file:///frame.jpg", episodes[0].artworkUrl)
        // TMDB lists three episodes here, so the ninth keeps its file name.
        assertEquals("Episode 9", episodes[2].title)
        assertNull(episodes[2].tmdbId)
        val season = library.seasonsOf(bare.id).first().single()
        assertEquals("Series 1", season.title)
        assertEquals("https://p/season1.jpg", season.posterUrl)
        assertEquals(1, tmdb.asked.count { it == "season 57243 1" })

        // A missing episode is asked about again, but only once the miss is old.
        matcher.matchPending()
        assertEquals(1, tmdb.asked.count { it == "season 57243 1" })
        clock += VideoMatcher.RETRY_MISSES_MS + 1
        matcher.matchPending()
        assertEquals(2, tmdb.asked.count { it == "season 57243 1" })
    }

    @Test
    fun withoutTmdbTheLibraryKeepsFileNamesAndTriesAgainLater() = runBlocking {
        val file = Movie(MediaId("local:movie:matrix"), "The Matrix", 1999, artworkUrl = "file:///frames/matrix.jpg")
        library.upsert(file, 1)
        tmdb.down = true

        assertEquals(VideoMatcher.Outcome.Unreachable, matcher.matchPending())
        assertEquals(file, library.item(file.id))
        assertEquals(listOf(file.id), library.videosToMatch(clock).map { it.id })

        tmdb.down = false
        assertEquals(VideoMatcher.Outcome.Done, matcher.matchPending())
        assertEquals(603L, (library.item(file.id) as Movie).tmdbId)
    }

    @Test
    fun titlesTmdbRefusesAreMissesAndDontHoldUpTheRest() = runBlocking {
        (1..4).forEach { library.upsert(Movie(MediaId("local:movie:p$it"), "A Poison $it"), 1) }
        val matrix = Movie(MediaId("local:movie:matrix"), "The Matrix", 1999)
        library.upsert(matrix, 1)

        assertEquals(VideoMatcher.Outcome.Done, matcher.matchPending())

        assertEquals(603L, (library.item(matrix.id) as Movie).tmdbId)
        assertTrue(library.videosToMatch(clock).isEmpty())
    }

    @Test
    fun aRefusedKeyStopsThePassAndLeavesEverythingToRetry() = runBlocking {
        library.upsert(Movie(MediaId("local:movie:matrix"), "The Matrix", 1999), 1)
        tmdb.badKey = true
        assertEquals(VideoMatcher.Outcome.KeyRefused, matcher.matchPending())
        assertEquals(1, tmdb.asked.size)
        assertEquals(1, library.videosToMatch(clock).size)
    }

    @Test
    fun noKeyMeansNoLookups() = runBlocking {
        library.upsert(Movie(MediaId("local:movie:matrix"), "The Matrix", 1999), 1)
        assertEquals(VideoMatcher.Outcome.NoCatalog, VideoMatcher(library, { null }, { clock }).matchPending())
    }
}

private class MemorySecrets(override val available: Boolean = true) : SecretStore {
    val saved = mutableMapOf<String, String>()

    override fun read(name: String) = saved[name]

    override fun write(name: String, value: String?) {
        if (value == null) saved.remove(name) else saved[name] = value
    }
}

class TmdbAccessTest {
    private val opened = mutableListOf<String>()
    private fun access(secrets: SecretStore, builtIn: String) = TmdbAccess(secrets, builtIn) { key ->
        opened += key
        if (key == "bad") throw CatalogKeyException("That isn't a TMDB key.")
        FakeTmdb(badKey = key == "typo", down = key == "offline")
    }

    @Test
    fun aSavedKeyWinsOverTheBuiltInOneAndBlankGoesBack() {
        val secrets = MemorySecrets()
        val tmdb = access(secrets, "built-in")
        assertEquals(TmdbKeySource.BuiltIn, tmdb.source())
        val first = tmdb.catalog()
        assertTrue(first === tmdb.catalog())

        tmdb.save("  mine ")
        assertEquals(TmdbKeySource.Saved, tmdb.source())
        tmdb.catalog()
        assertEquals(listOf("built-in", "mine"), opened)

        tmdb.save(" ")
        assertEquals(TmdbKeySource.BuiltIn, tmdb.source())
    }

    @Test
    fun aKeyTmdbRefusesIsNotSaved() {
        val secrets = MemorySecrets()
        val tmdb = access(secrets, "built-in")
        assertFailsWith<CatalogKeyException> { tmdb.save("typo") }
        assertFailsWith<CatalogException> { tmdb.save("offline") }
        assertFailsWith<CatalogKeyException> { tmdb.save("bad") }
        assertEquals(TmdbKeySource.BuiltIn, tmdb.source())
        assertTrue(secrets.saved.isEmpty())

        tmdb.reportKey(accepted = false)
        assertTrue(tmdb.keyRefused)
        tmdb.save("mine")
        assertEquals(false, tmdb.keyRefused)
    }

    @Test
    fun theEnvironmentKeyComesBeforeTheBuiltInOneAndASavedKeyBeatsBoth() {
        assertEquals("env", fallbackTmdbKey(" env ", "built-in"))
        assertEquals("built-in", fallbackTmdbKey(null, "built-in"))
        assertEquals("built-in", fallbackTmdbKey("  ", "built-in"))
        assertEquals("", fallbackTmdbKey(null, ""))

        val secrets = MemorySecrets()
        val tmdb = access(secrets, fallbackTmdbKey("env", ""))
        assertEquals(TmdbKeySource.BuiltIn, tmdb.source())
        tmdb.catalog()
        tmdb.save("mine")
        assertEquals(TmdbKeySource.Saved, tmdb.source())
        assertEquals(listOf("env", "mine"), opened)
    }

    @Test
    fun noKeyOrABadOneOpensNothing() {
        assertEquals(TmdbKeySource.None, access(MemorySecrets(), "").source())
        assertNull(access(MemorySecrets(), " ").catalog())
        assertNull(access(MemorySecrets(), "bad").catalog())
        assertNull(access(MemorySecrets(available = false), "").catalog())
    }
}
