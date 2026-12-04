package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.streaming.FakeFiles
import ca.taibo.mediaplayer.streaming.FakeStreaming
import ca.taibo.mediaplayer.streaming.MediaCache
import ca.taibo.mediaplayer.streaming.SourceResolver
import ca.taibo.mediaplayer.streaming.StreamFollower
import ca.taibo.mediaplayer.streaming.TmdbIds
import ca.taibo.mediaplayer.streaming.VideoTarget
import ca.taibo.mediaplayer.db.StoredSource
import ca.taibo.mediaplayer.db.StoredTorrent
import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.EpisodeDetail
import ca.taibo.mediaplayer.engine.ExternalIds
import ca.taibo.mediaplayer.engine.MovieDetail
import ca.taibo.mediaplayer.engine.SeasonDetail
import ca.taibo.mediaplayer.engine.SeasonSummary
import ca.taibo.mediaplayer.engine.ShowDetail
import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentInfo
import ca.taibo.mediaplayer.engine.VideoCatalog
import ca.taibo.mediaplayer.engine.VideoHit
import ca.taibo.mediaplayer.engine.VideoKind
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.MediaSource
import ca.taibo.mediaplayer.model.Show
import ca.taibo.mediaplayer.playback.VideoState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Show 20: season 1 has three episodes, season 2 two (E1 with no still, E2 with no air date), season 3 one that hasn't aired. */
private class Seasons : VideoCatalog {
    var down = false

    private fun ep(season: Int, n: Int, aired: String? = "2010-01-0$n", still: String? = "still/$season/$n") =
        EpisodeDetail(season * 100L + n, season, n, "S$season E$n", null, still, aired, 45, emptyList())

    private val seasons = mapOf(
        0 to listOf(ep(0, 1)),
        1 to listOf(ep(1, 1), ep(1, 2), ep(1, 3)),
        2 to listOf(ep(2, 1, still = null), ep(2, 2, aired = null)),
        3 to listOf(ep(3, 1, aired = "2099-01-01")),
    )

    override fun searchMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun searchShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupMovies(query: String, year: Int?) = emptyList<VideoHit>()

    override fun lookupShows(query: String, year: Int?) = emptyList<VideoHit>()

    override fun movie(id: Long) = MovieDetail(id, "", null, null, null, null, null, null, emptyList(), emptyList(), null)

    override fun show(id: Long): ShowDetail {
        if (down) throw IllegalStateException("down")
        val summaries = seasons.map { (n, list) -> SeasonSummary(n, "Season $n", list.size, 2010, null, null) }
        return ShowDetail(id, "Sherlock Holmes", null, 2010, null, null, "backdrop/$id", emptyList(), emptyList(), null, summaries)
    }

    override fun season(showId: Long, number: Int): SeasonDetail {
        if (down) throw IllegalStateException("down")
        return SeasonDetail(number.toLong(), number, "Season $number", null, null, seasons[number].orEmpty())
    }

    override fun trending(kind: VideoKind) = emptyList<VideoHit>()

    override fun externalIds(kind: VideoKind, id: Long) = ExternalIds(null, null)
}

private class Streams(override val streams: Boolean = true, var answer: VideoAvailability? = VideoAvailability.ReadyToStream) : VideoResolver {
    val resolved = mutableListOf<VideoTarget>()

    override fun known(target: VideoTarget): VideoAvailability? = null

    override suspend fun resolve(target: VideoTarget): VideoAvailability? {
        resolved += target
        return answer
    }
}

class NextEpisodesTest {
    private val library = openMediaLibrary(null)
    private val catalog = Seasons()
    private val resolver = Streams()

    // 2025-12-02.
    private val today = { 20_424L }
    private val next = NextEpisodes(library, today, { catalog }, resolver)

    private fun streamed(season: Int, n: Int) = TmdbIds.episodeItem(20, "Sherlock Holmes", season, n, "S$season E$n", 45, null, null)

    @Test
    fun aStreamedEpisodeLeadsToTheNextInItsSeason() = runTest {
        val after = next.after(streamed(1, 1))
        assertEquals(TmdbIds.episode(20, 1, 2), after?.id)
        assertEquals("S1 E2", after?.title)
        assertEquals("still/1/2", after?.backdropUrl)
        assertEquals("Sherlock Holmes", after?.showTitle)
    }

    @Test
    fun aSeasonsLastEpisodeLeadsToTheNextSeason() = runTest {
        assertEquals(TmdbIds.episode(20, 2, 1), next.after(streamed(1, 3))?.id)
    }

    @Test
    fun anEpisodeWithNoStillShowsTheShowsBackdrop() = runTest {
        assertEquals("backdrop/20", next.after(streamed(1, 3))?.backdropUrl)
    }

    @Test
    fun anEpisodeWithNoAirDateCountsAsAired() = runTest {
        assertEquals(TmdbIds.episode(20, 2, 2), next.after(streamed(2, 1))?.id)
    }

    @Test
    fun theShowsLastAiredEpisodeLeadsNowhere() = runTest {
        assertNull(next.after(streamed(2, 2)))
        assertNull(next.after(streamed(0, 1)))
    }

    @Test
    fun withoutStreamingOrTmdbAStreamedEpisodeLeadsNowhere() = runTest {
        assertNull(NextEpisodes(library, today, { catalog }, Streams(streams = false)).after(streamed(1, 1)))
        assertNull(NextEpisodes(library, today, { null }, resolver).after(streamed(1, 1)))
        catalog.down = true
        assertNull(next.after(streamed(1, 1)))
    }

    @Test
    fun aLocalEpisodeLeadsToTheNextOnTheDeviceAcrossSeasons() = runTest {
        val show = Show(MediaId("local:show:1"), "Local")
        library.upsert(show, 1)
        val s1e1 = Episode(MediaId("local:ep:1"), "One", show.id, 1, 1)
        val s1e2 = Episode(MediaId("local:ep:2"), "Two", show.id, 1, 2)
        val s2e1 = Episode(MediaId("local:ep:3"), "Three", show.id, 2, 1)
        listOf(s1e1, s1e2, s2e1).forEach { library.upsert(it, 1) }

        assertEquals(s1e2.id, next.after(s1e1)?.id)
        assertEquals(s2e1.id, next.after(s1e2)?.id)
        assertNull(next.after(s2e1))
    }

    @Test
    fun aStreamedEpisodeFollowsTmdbAndPlaysTheLibrarysFileOfIt() = runTest {
        // The library holds E1 and E3 under the TMDB show, as files matched to it: E1 doesn't skip to E3.
        library.upsert(Show(TmdbIds.show(20), "Sherlock Holmes"), 1)
        val e3 = Episode(MediaId("local:ep:e3"), "Three", TmdbIds.show(20), 1, 3)
        library.upsert(Episode(MediaId("local:ep:e1"), "One", TmdbIds.show(20), 1, 1), 1)
        library.upsert(e3, 1)
        assertEquals(TmdbIds.episode(20, 1, 2), next.after(streamed(1, 1))?.id)
        assertEquals(e3.id, next.after(streamed(1, 2))?.id)
    }

    @Test
    fun aSeasonsLastStreamedEpisodeLeadsToTheNextSeasonsFileOnTheDevice() = runTest {
        library.upsert(Show(TmdbIds.show(20), "Sherlock Holmes"), 1)
        val s2e1 = Episode(MediaId("local:ep:s2e1"), "S2 One", TmdbIds.show(20), 2, 1)
        library.upsert(s2e1, 1)
        assertEquals(s2e1.id, next.after(streamed(1, 3))?.id)
    }

    @Test
    fun aFailingResolverReadsAsCantPlay() = runTest {
        val throwing = object : VideoResolver {
            override val streams = true
            override fun known(target: VideoTarget): VideoAvailability? = null
            override suspend fun resolve(target: VideoTarget): VideoAvailability? = throw IllegalStateException("engine gone")
        }
        val failing = NextEpisodes(library, today, { catalog }, throwing)
        assertFalse(failing.prepare(streamed(1, 2)))
        assertFalse(failing.prefetch(streamed(1, 2)))
    }

    @Test
    fun preparingFindsAStreamedEpisodeASourceAndLeavesLocalOnesAlone() = runTest {
        assertTrue(next.prepare(streamed(1, 2)))
        assertEquals(listOf(VideoTarget(20, null, 1, 2)), resolver.resolved)
        resolver.answer = VideoAvailability.NotFound
        assertFalse(next.prepare(streamed(1, 3)))
        assertTrue(next.prepare(Episode(MediaId("local:ep:9"), "Nine", MediaId("local:show:1"), 1, 9)))
    }

    private val engine = FakeStreaming()
    private val files = FakeFiles()
    private val sources = SourceResolver(library, engine, files) { 1L }
    private val follower = StreamFollower(engine, sources, MediaCache(library, engine, files, { 1L }), { 1L })
    private val withFollower = NextEpisodes(library, today, { catalog }, resolver, follower)

    // Episodes 1 and 2 of season 1 stream from one pack.
    private fun pack() {
        val pack = TorrentInfo(
            "pack", "Sherlock.Holmes.S01",
            listOf(TorrentFileInfo(0, "S01E01.mkv", 500_000_000, false, true), TorrentFileInfo(1, "S01E02.mkv", 500_000_000, false, true)),
        )
        engine.torrentsByLink["magnet:pack"] = pack
        library.saveTorrent(StoredTorrent("pack", "magnet:pack", pack.name), 1)
        library.addSource(TmdbIds.episode(20, 1, 1), StoredSource(MediaSource.TorrentFile("pack", 0), null, false, 1))
        library.addSource(TmdbIds.episode(20, 1, 2), StoredSource(MediaSource.TorrentFile("pack", 1), null, false, 1))
    }

    private fun watching(episode: Episode?) = VideoState(item = episode, playing = true, positionMs = 1_000, durationMs = 2_700_000)

    @Test
    fun prefetchingAStreamedEpisodeFetchesItsStartAndKeepsItsTorrent() = runTest {
        pack()
        assertTrue(withFollower.prefetch(streamed(1, 2)))
        assertEquals(listOf("pack" to 1), engine.prefetches)
        assertEquals(setOf("pack"), follower.busyHashes())

        resolver.answer = VideoAvailability.NotFound
        assertFalse(withFollower.prefetch(streamed(1, 3)))
        assertEquals(1, engine.prefetches.size)
    }

    @Test
    fun aPrefetchEndsWhenItsEpisodePlays() = runTest {
        pack()
        follower.step(watching(streamed(1, 1)))
        withFollower.prefetch(streamed(1, 2))
        follower.step(watching(streamed(1, 1)))
        assertEquals(emptyList(), engine.stoppedPrefetches)

        follower.step(watching(streamed(1, 2)))
        // Its full download goes on, so nothing is stopped.
        assertEquals(emptyList(), engine.stoppedPrefetches)
        withFollower.release()
        assertEquals(emptyList(), engine.stoppedPrefetches)
    }

    @Test
    fun aPrefetchEndsWhenSomethingElseOpensOrThePlayerCloses() = runTest {
        pack()
        follower.step(watching(streamed(1, 1)))
        withFollower.prefetch(streamed(1, 2))
        follower.step(watching(TmdbIds.episodeItem(30, "Other", 1, 1, "Other", null, null, null)))
        assertEquals(listOf("pack" to 1), engine.stoppedPrefetches)

        follower.step(watching(streamed(1, 1)))
        withFollower.prefetch(streamed(1, 2))
        withFollower.release()
        assertEquals(listOf("pack" to 1, "pack" to 1), engine.stoppedPrefetches)
    }

    @Test
    fun airDatesCountDaysFrom1970() {
        assertEquals(0L, epochDay("1970-01-01"))
        assertEquals(20_424L, epochDay("2025-12-02"))
        assertEquals(11_016L, epochDay("2000-02-29"))
        assertNull(epochDay("2025-13-01"))
        assertNull(epochDay("soon"))
    }
}
