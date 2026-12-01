package ca.taibo.mediaplayer.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoNamesTest {
    private fun movie(path: String, title: String, year: Int?) {
        val name = parseVideoName(path)
        assertFalse(name.isEpisode, "$path is a movie, got $name")
        assertEquals(title to year, name.title to name.year, path)
    }

    private fun episode(path: String, show: String, season: Int, episode: Int, title: String? = null) {
        val name = parseVideoName(path)
        assertEquals(listOf(show, season, episode, title), listOf(name.title, name.season, name.episode, name.episodeTitle), path)
    }

    @Test
    fun movies() {
        movie("The.Matrix.1999.1080p.BluRay.x264.mkv", "The Matrix", 1999)
        movie("Inception (2010).mkv", "Inception", 2010)
        movie("Inception 2010 2160p UHD BluRay x265 HDR10-GROUP.mkv", "Inception", 2010)
        movie("Mad.Max.Fury.Road.2015.720p.WEB-DL.DD5.1.H264-FGT.mp4", "Mad Max Fury Road", 2015)
        movie("Spirited_Away_2001_BDRip.avi", "Spirited Away", 2001)
        movie("2001.A.Space.Odyssey.1968.1080p.mkv", "2001 A Space Odyssey", 1968)
        movie("1917.2019.2160p.WEB-DL.mkv", "1917", 2019)
        movie("1917.mkv", "1917", null)
        movie("Blade Runner 2049.mkv", "Blade Runner 2049", null)
        movie("Blade.Runner.2049.2017.1080p.mkv", "Blade Runner 2049", 2017)
        movie("Big Buck Bunny.mp4", "Big Buck Bunny", null)
        movie("Charlotte's Web 2006 DVDRip.avi", "Charlotte's Web", 2006)
        movie("Mr. Smith Goes to Washington (1939) [1080p].mkv", "Mr. Smith Goes to Washington", 1939)
        movie("[YTS] Parasite (2019) [1080p] [BluRay].mp4", "Parasite", 2019)
        movie("Movies/The Matrix (1999)/The Matrix.mkv", "The Matrix", 1999)
        movie("Movies/Arrival (2016)/Arrival (2016) Bluray-1080p.mkv", "Arrival", 2016)
        movie("Movies/Dune (2021)/1080p.mkv", "Dune", 2021)
        movie("Amélie.2001.FRENCH.720p.mov", "Amélie", 2001)
    }

    @Test
    fun episodes() {
        episode("Breaking.Bad.S01E02.720p.mkv", "Breaking Bad", 1, 2)
        episode("Breaking Bad/Season 1/Breaking.Bad.S01E02.720p.mkv", "Breaking Bad", 1, 2)
        episode("Breaking Bad/Season 1/1x03.mkv", "Breaking Bad", 1, 3)
        episode("Breaking.Bad.S01E02.Cats.in.the.Bag.720p.BluRay.x264.mkv", "Breaking Bad", 1, 2, "Cats in the Bag")
        episode("the.office.us.s05e14.hdtv.xvid.avi", "the office us", 5, 14)
        episode("Game of Thrones - S08E06 - The Iron Throne.mkv", "Game of Thrones", 8, 6, "The Iron Throne")
        episode("Friends 3x07 The One with the Race Car Bed.avi", "Friends", 3, 7, "The One with the Race Car Bed")
        episode("Doctor.Who.2005.S01E01.Rose.mkv", "Doctor Who", 1, 1, "Rose")
        episode("Severance.S02E01E02.2160p.ATVP.WEB-DL.mkv", "Severance", 2, 1)
        episode("The Wire/Season 2/01.mkv", "The Wire", 2, 1)
        episode("The Wire/Season 2/03 - Hot Shots.mkv", "The Wire", 2, 3, "Hot Shots")
        episode("The Wire/Season 2/Episode 4.mkv", "The Wire", 2, 4)
        episode("Shows/Fargo/S02/E05.mkv", "Fargo", 2, 5)
        episode("Fargo/Fargo.S03.1080p.BluRay.x265/07.mkv", "Fargo", 3, 7)
        episode("Seinfeld/Specials/01.mkv", "Seinfeld", 0, 1)
        episode("Sherlock/S01E03.mkv", "Sherlock", 1, 3)
        episode("[SubsPlease] Frieren - 05 (1080p) [ABCD1234].mkv", "Frieren", 1, 5)
        episode("Planet Earth II Season 1 Episode 3.mp4", "Planet Earth II", 1, 3)
        episode("lost_s01e04.avi", "lost", 1, 4)
    }

    @Test
    fun anEpisodeTakesItsShowsYearFromTheFolder() {
        assertEquals(2005, parseVideoName("Doctor Who (2005)/Season 1/Doctor.Who.S01E01.mkv").year)
        assertEquals(1963, parseVideoName("Doctor Who (1963)/Doctor Who - 1x01.mkv").year)
        assertEquals(null, parseVideoName("Torchwood (2006)/Doctor.Who.S01E01.mkv").year)
    }

    @Test
    fun anEpisodeWithoutAShowNameStillParses() {
        val name = parseVideoName("S01E01.mkv")
        assertTrue(name.isEpisode)
        assertEquals("Unknown show", name.title)
    }

    @Test
    fun qualityComesFromTheNameOrItsFolder() {
        val uhd = parseVideoName("Inception 2010 2160p UHD BluRay x265 HDR10-GROUP.mkv")
        assertEquals(Triple(2160, true, "hevc"), Triple(uhd.resolution, uhd.hdr, uhd.codec))
        val hd = parseVideoName("The.Matrix.1999.1080p.BluRay.x264.mkv")
        assertEquals(Triple(1080, false, "h264"), Triple(hd.resolution, hd.hdr, hd.codec))
        val dv = parseVideoName("Dune.2021.2160p.WEB-DL.DV.HEVC.mkv")
        assertEquals(Triple(2160, true, "hevc"), Triple(dv.resolution, dv.hdr, dv.codec))
        val pack = parseVideoName("Fargo/Fargo.S03.1080p.BluRay.x265/07.mkv")
        assertEquals(1080 to "hevc", pack.resolution to pack.codec)
        val plain = parseVideoName("Big Buck Bunny.mp4")
        assertEquals(Triple(null, false, null), Triple(plain.resolution, plain.hdr, plain.codec))
    }

    @Test
    fun aTitleWithBarePixelsIsNotAnEpisode() {
        assertFalse(parseVideoName("Clip 1920x1080.mp4").isEpisode)
    }
}
