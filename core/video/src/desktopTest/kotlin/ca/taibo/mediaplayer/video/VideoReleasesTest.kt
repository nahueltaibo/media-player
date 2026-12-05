package ca.taibo.mediaplayer.video

import ca.taibo.mediaplayer.engine.TorrentFileInfo
import ca.taibo.mediaplayer.engine.TorrentHit
import ca.taibo.mediaplayer.engine.TorrentInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VideoReleasesTest {
    private fun hit(title: String, seeders: Int?, gb: Double? = null) =
        TorrentHit(title, "magnet:$title", null, gb?.let { (it * 1e9).toLong() }, seeders, false, 0)

    private fun info(name: String, vararg files: Pair<String, Long>) = TorrentInfo(
        "h", name,
        files.mapIndexed { i, (path, mb) ->
            val video = path.substringAfterLast('.').lowercase() in setOf("mkv", "mp4", "avi")
            TorrentFileInfo(i, path, mb * 1_000_000, audio = false, video = video)
        },
    )

    /** Results as the indexes return them for "Night of the Living Dead 1968", in their order. */
    private val movieSearch = listOf(
        hit("Night of the Living Dead 1968 CAM", 500),
        hit("Night.of.the.Living.Dead.1990.1080p.BluRay.x264-GRP", 100, 9.0),
        hit("Night of the Living Dead (1968) [720p] [BluRay] [YTS.MX]", 300, 0.8),
        hit("Return of the Living Dead 1985 1080p BluRay", 80, 9.0),
        hit("Night of the Living Dead 1968 2160p UHD BluRay REMUX HDR HEVC", 20, 61.0),
        hit("Night.of.the.Living.Dead.1968.1080p.BluRay.x264-AMIABLE", 40, 7.9),
        hit("Night of the Living Dead 1968 480p DVDRip XviD", 50, 0.7),
        hit("Night of the Living Dead 1968 1080p WEB-DL", 0, 4.0),
        hit("Night of the Living Dead 1968 Trailer 1080p", 10),
    )

    @Test
    fun moviesFitTitleAndYearAndWeighQualitySeedersAndSize() {
        val ranked = VideoReleases.movies(movieSearch, "Night of the Living Dead", null, 1968).map { it.hit.title }
        // The 8 GB 1080p would fill most of the cache; the small, well-seeded 720p goes first.
        assertEquals(
            listOf(
                "Night of the Living Dead (1968) [720p] [BluRay] [YTS.MX]",
                "Night.of.the.Living.Dead.1968.1080p.BluRay.x264-AMIABLE",
                "Night of the Living Dead 1968 2160p UHD BluRay REMUX HDR HEVC",
                "Night of the Living Dead 1968 1080p WEB-DL",
            ),
            ranked,
        )
    }

    @Test
    fun aMuchBetterSeeded720pBeatsAThinly1080p() {
        val ranked = VideoReleases.movies(
            listOf(hit("Arrival 2016 1080p WEB", 2), hit("Arrival 2016 720p BluRay", 500)), "Arrival", null, 2016,
        )
        assertEquals("Arrival 2016 720p BluRay", ranked.first().hit.title)
    }

    @Test
    fun aShortWebSeededClipIsntTheMovie() {
        fun found(title: String, gb: Double, seeders: Int?, webSeed: Boolean = false) =
            TorrentHit(title, "magnet:$title", null, (gb * 1e9).toLong(), seeders, webSeed, 0)
        val hits = listOf(
            found("Night of the Living Dead |1968| WebRip US (HD 1080p)", 0.008, null, webSeed = true),
            found("Night of the Living Dead (1968) [1080p] [BluRay] [YTS.MX]", 1.5, 120),
            found("Night.of.the.Living.Dead.1968.1080p.BluRay.H264.AAC-RARBG", 1.8, 60),
            found("Night of the Living Dead 1968 720p BluRay x264", 0.79, 30),
        )
        val ranked = VideoReleases.movies(hits, "Night of the Living Dead", null, 1968, runtimeMin = 96).map { it.hit.title }
        assertEquals("Night of the Living Dead (1968) [1080p] [BluRay] [YTS.MX]", ranked.first())
        assertEquals(3, ranked.size)
        // Without a runtime a 300 MB floor still turns the clip away.
        assertEquals(3, VideoReleases.movies(hits, "Night of the Living Dead", null, 1968).size)
        // A clip inside a torrent of the right name doesn't play as the movie either.
        assertNull(VideoReleases.movieFile(info("Night of the Living Dead 1968", "clip.mp4" to 8), "Night of the Living Dead", 1968, 96))
    }

    @Test
    fun trailersTeasersAndPromosArentTheMovie() {
        val ranked = VideoReleases.movies(
            listOf(
                hit("Dune Part Three 2026 Official Teaser 2160p", 90, 1.2),
                hit("Dune Part Three 2026 Trailers 1080p", 90, 0.9),
                hit("Dune.Part.Three.2026.Promo.1080p", 90, 0.8),
                hit("Dune Part Three 2026 1080p WEB", 5, 3.0),
            ),
            "Dune: Part Three", null, 2026,
        )
        assertEquals(listOf("Dune Part Three 2026 1080p WEB"), ranked.map { it.hit.title })
    }

    @Test
    fun aReasonablySized1080pBeatsAHugeOne() {
        val ranked = VideoReleases.movies(
            listOf(hit("Arrival 2016 1080p BluRay x264", 60, 9.5), hit("Arrival 2016 1080p WEBRip x264", 50, 2.1)), "Arrival", null, 2016,
        )
        assertEquals("Arrival 2016 1080p WEBRip x264", ranked.first().hit.title)
    }

    @Test
    fun aMovieMatchesItsOriginalTitleAndAYearOffByOne() {
        val ranked = VideoReleases.movies(
            listOf(hit("Le.Fabuleux.Destin.d.Amelie.Poulain.2002.1080p", 9), hit("Amelie 2001 720p", 4)),
            "Amélie", "Le Fabuleux Destin d'Amélie Poulain", 2001,
        )
        assertEquals(2, ranked.size)
    }

    /** Results for "Sherlock Holmes S01" and "Sherlock Holmes S01E02", wanting season 1, episode 2. */
    private val showSearch = listOf(
        hit("Sherlock.Holmes.1954.S01.COMPLETE.720p.WEB.x264", 10, 6.0),
        hit("Sherlock Holmes S01E02 The Case of the Cunningham Heritage 1080p", 30, 1.2),
        hit("Sherlock Holmes Season 1 1080p WEB-DL", 5, 14.0),
        hit("Sherlock Holmes S01-S02 Complete 1080p", 8, 30.0),
        hit("Sherlock Holmes S02 1080p", 50),
        hit("Sherlock Holmes S01E03 1080p", 40),
        hit("Sherlock 2010 S01 1080p BluRay", 90),
        hit("Sherlock Holmes 1x02 720p", 2),
        hit("Sherlock Holmes S01 CAM", 90),
    )

    @Test
    fun seasonPacksComeBeforeTheSingleEpisode() {
        val ranked = VideoReleases.episodes(showSearch, "Sherlock Holmes", 1954, 1, 2)
        assertEquals(
            listOf(
                "Sherlock Holmes Season 1 1080p WEB-DL" to ReleaseKind.Season,
                "Sherlock.Holmes.1954.S01.COMPLETE.720p.WEB.x264" to ReleaseKind.Season,
                "Sherlock Holmes S01-S02 Complete 1080p" to ReleaseKind.Seasons,
                "Sherlock Holmes S01E02 The Case of the Cunningham Heritage 1080p" to ReleaseKind.Episode,
                "Sherlock Holmes 1x02 720p" to ReleaseKind.Episode,
            ),
            ranked.map { it.hit.title to it.kind },
        )
    }

    @Test
    fun kindsOfShowReleases() {
        fun kind(title: String) = VideoReleases.kindOf(title, "The Office", 2005, 3, 4)
        assertEquals(ReleaseKind.Season, kind("The.Office.S03.1080p.WEB"))
        assertEquals(ReleaseKind.Season, kind("The Office (2005) Season 3 720p"))
        assertEquals(ReleaseKind.Seasons, kind("The Office Seasons 1-9 Complete"))
        assertEquals(ReleaseKind.Seasons, kind("The Office Complete Series 1080p"))
        assertEquals(ReleaseKind.Episode, kind("The.Office.S03E04.720p"))
        assertEquals(ReleaseKind.Episode, kind("The Office 3x04 Grief Counseling"))
        assertEquals(ReleaseKind.Episode, VideoReleases.kindOf("The.Office.S03E03E04.720p", "The Office", 2005, 3, 4))
        assertNull(kind("The Office S04 1080p"))
        assertNull(kind("The Office S03E05 720p"))
        assertNull(kind("The Office Seasons 4-9"))
        assertNull(kind("Office Space 1999 1080p"))
    }

    @Test
    fun packFilesMapByS01E02Names() {
        val pack = info(
            "Sherlock.Holmes.S01.720p",
            "Sherlock.Holmes.S01E01.720p.mkv" to 400,
            "Sherlock.Holmes.S01E02.720p.mkv" to 410,
            "Sample/sherlock.holmes.s01e02.sample.mkv" to 20,
            "Sherlock.Holmes.S01E02.720p.nfo" to 1,
        )
        assertEquals(mapOf(1 to 0, 2 to 1), VideoReleases.episodeFiles(pack, 1))
    }

    @Test
    fun packFilesMapBy1x02Names() {
        val pack = info("Sherlock Holmes Season 1", "Sherlock Holmes 1x01 - The Case of the Cunningham Heritage.avi" to 350, "Sherlock Holmes 1x02 - The Belligerent Ghost.avi" to 350)
        assertEquals(mapOf(1 to 0, 2 to 1), VideoReleases.episodeFiles(pack, 1))
    }

    @Test
    fun packFilesMapBySeasonFolders() {
        val pack = info("Sherlock Holmes", "Season 1/01.mkv" to 500, "Season 1/02.mkv" to 500, "Season 2/01.mkv" to 500, "Season 1/02.srt" to 1)
        assertEquals(mapOf(1 to 0, 2 to 1), VideoReleases.episodeFiles(pack, 1))
        assertEquals(mapOf(1 to 2), VideoReleases.episodeFiles(pack, 2))
    }

    @Test
    fun aPackNamedForItsSeasonNumbersBareFiles() {
        val pack = info("Sherlock.Holmes.S01.1080p", "01 - The Case of the Cunningham Heritage.mkv" to 900, "02 - The Belligerent Ghost.mkv" to 900)
        assertEquals(mapOf(1 to 0, 2 to 1), VideoReleases.episodeFiles(pack, 1))
    }

    @Test
    fun aLoneFileNamedForAnotherEpisodeDoesntPlayThisOne() {
        val wrong = info("Sherlock.Holmes.S01.720p", "Sherlock.Holmes.S01E05.mkv" to 400)
        assertNull(VideoReleases.episodeFile(wrong, 1, 2))
        assertEquals(0, VideoReleases.episodeFile(wrong, 1, 5))
        assertEquals(0, VideoReleases.episodeFile(info("Sherlock Holmes S01E02", "video.mkv" to 400), 1, 2))
    }

    @Test
    fun aDoubleEpisodeFileHoldsBothNumbers() {
        val pack = info("Show.S01", "Show.S01E01E02.mkv" to 800, "Show.S01E03-E04.mkv" to 800, "Show.S01E05.mkv" to 400)
        assertEquals(mapOf(1 to 0, 2 to 0, 3 to 1, 4 to 1, 5 to 2), VideoReleases.episodeFiles(pack, 1))
    }

    @Test
    fun anAnthologyPlaysTheFileNamedForTheMovie() {
        val box = info(
            "Romero Collection",
            "Martin (1978).mkv" to 1_500,
            "Night of the Living Dead (1968).mkv" to 1_400,
            "Dawn of the Dead (1978).mkv" to 1_450,
        )
        assertEquals(1, VideoReleases.movieFile(box, "Night of the Living Dead", 1968))
        assertNull(VideoReleases.movieFile(box, "Day of the Dead", 1985))
        val extras = info("Arrival", "feature.mkv" to 2_000, "Extras/Featurette.mkv" to 300)
        assertEquals(0, VideoReleases.movieFile(extras, "Arrival", 2016))
    }

    @Test
    fun aMoviePlaysItsLargestVideoFileNotTheSample() {
        val movie = info("Arrival.2016.1080p", "Sample/arrival.sample.mkv" to 30, "Arrival.2016.1080p.mkv" to 2_000, "Extras/Featurette.mkv" to 300)
        assertEquals(1, VideoReleases.movieFile(movie))
    }
}
