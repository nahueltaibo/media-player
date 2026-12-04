package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoTrackPicksTest {
    private val library = openMediaLibrary(null)
    private val picks = VideoTrackPicks(library)

    private val show = MediaId("tmdb:show:1399")
    private fun episode(s: Int, e: Int) = Episode(MediaId("tmdb:episode:1399:$s:$e"), "Episode $e", show, s, e)
    private val movie = Movie(MediaId("tmdb:movie:603"), "The Matrix")
    private val otherMovie = Movie(MediaId("tmdb:movie:604"), "The Matrix Reloaded")

    private fun track(id: String, language: String?, selected: Boolean = false, forced: Boolean = false) =
        MediaTrackOption(id, id, language, selected, forced = forced)

    // Russian by default, as the bug's show was.
    private val audio = listOf(track("0:0", "ru", selected = true), track("1:0", "en"))
    private val subtitles = listOf(track("2:0", "ru"), track("3:0", "en", forced = true), track("4:0", "eng"))

    @Test
    fun theSavedLanguageIsPicked() {
        picks.pickedAudio(episode(1, 1), "en")
        picks.pickedSubtitle(episode(1, 1), "en")
        val pref = picks.preferenceFor(episode(1, 1))
        assertEquals(TrackChoice.Select("1:0"), chooseAudio(pref, audio))
        assertEquals(TrackChoice.Select("4:0"), chooseSubtitle(pref, subtitles, shown = null, audio = "en"))
    }

    @Test
    fun anEpisodeInheritsItsShowsPick() {
        picks.pickedAudio(episode(1, 1), "en")
        picks.pickedSubtitle(episode(1, 1), "en")
        assertEquals(TrackPreference(audio = "en", subtitle = "en"), picks.preferenceFor(episode(3, 7)))
    }

    @Test
    fun aMissingLanguageFallsBackToTheDefault() {
        val pref = TrackPreference(audio = "fr", subtitle = "fr")
        assertEquals(TrackChoice.Keep, chooseAudio(pref, audio))
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, subtitles, shown = null, audio = "ru"))
    }

    @Test
    fun subtitlesTurnedOffStayOff() {
        picks.pickedSubtitle(movie, "en")
        picks.pickedSubtitlesOff(movie)
        val pref = picks.preferenceFor(movie)
        assertTrue(pref.subtitlesOff)
        assertTrue(pref.decidesSubtitles)
        assertEquals(TrackChoice.Off, chooseSubtitle(pref, subtitles, shown = subtitles[1], audio = "ru"))
        assertEquals(TrackChoice.Off, chooseSubtitle(pref, subtitles + track("5:0", "en"), shown = null, audio = "ru"))
    }

    @Test
    fun aTitleWithNoPickTakesTheLastPick() {
        picks.pickedAudio(movie, "en")
        picks.pickedSubtitle(movie, "es")
        val pref = picks.preferenceFor(otherMovie)
        assertEquals(TrackPreference(audio = "en", subtitle = "es", subtitleWhenForeign = true), pref)
        assertFalse(pref.decidesSubtitles)
        // The last pick's subtitle shows over audio in another language only.
        val spanish = listOf(track("2:0", "es"))
        assertEquals(TrackChoice.Select("2:0"), chooseSubtitle(pref, spanish, shown = null, audio = "en"))
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, spanish, shown = null, audio = "spa"))
    }

    @Test
    fun offIsKeptForItsTitleOnly() {
        picks.pickedSubtitle(movie, "en")
        picks.pickedSubtitlesOff(movie)
        val pref = picks.preferenceFor(otherMovie)
        assertFalse(pref.subtitlesOff)
        assertEquals("en", pref.subtitle)
    }

    @Test
    fun aTitlesOwnPickBeatsTheLastPick() {
        picks.pickedAudio(episode(1, 1), "en")
        picks.pickedAudio(movie, "ru")
        picks.pickedSubtitlesOff(movie)
        assertEquals("en", picks.preferenceFor(episode(1, 2)).audio)
        assertEquals(TrackPreference(audio = "ru", subtitlesOff = true), picks.preferenceFor(movie))
    }

    @Test
    fun aPickOfUnknownLanguageChangesNothing() {
        picks.pickedAudio(movie, "ru")
        picks.pickedSubtitlesOff(movie)
        picks.pickedAudio(movie, "und")
        picks.pickedSubtitle(movie, "und")
        picks.pickedSubtitle(movie, "")
        assertEquals(TrackPreference(audio = "ru", subtitlesOff = true), picks.preferenceFor(movie))
    }

    @Test
    fun aLanguageCalledOffDoesntTurnSubtitlesOff() {
        picks.pickedSubtitle(movie, "off")
        assertEquals(TrackPreference(), picks.preferenceFor(movie))
    }

    @Test
    fun garbageDecodesToNothing() {
        assertNull(TrackPick.decode(";;"))
        assertNull(TrackPick.decode("audio="))
        assertNull(TrackPick.decode("nonsense"))
        assertEquals(TrackPick(subtitlesOff = true), TrackPick.decode("subtitle=OFF"))
        assertEquals(TrackPick(audio = "en"), TrackPick.decode(";audio=EN;;subtitle="))
    }

    @Test
    fun theShownMatchingSubtitleIsKept() {
        val pref = TrackPreference(subtitle = "en")
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, subtitles, shown = subtitles[2], audio = "ru"))
        // A forced one gives way to a full one in the same language.
        assertEquals(TrackChoice.Select("4:0"), chooseSubtitle(pref, subtitles, shown = subtitles[1], audio = "ru"))
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, subtitles.take(2), shown = subtitles[1], audio = "ru"))
    }

    @Test
    fun aLaterSubtitleInTheSavedLanguageIsPicked() {
        val pref = TrackPreference(subtitle = "en")
        val before = listOf(track("2:0", "ru", selected = true))
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, before, shown = before[0], audio = "ru"))
        val after = before + track("3:0", "en-US")
        assertEquals(TrackChoice.Select("3:0"), chooseSubtitle(pref, after, shown = after[0], audio = "ru"))
    }

    @Test
    fun noPickKeepsWhatThePlayerChose() {
        val pref = picks.preferenceFor(movie)
        assertEquals(TrackPreference(), pref)
        assertEquals(TrackChoice.Keep, chooseAudio(pref, audio))
        assertEquals(TrackChoice.Keep, chooseSubtitle(pref, subtitles, shown = null, audio = "ru"))
    }

    @Test
    fun theSelectedAudioInTheLanguageIsKept() {
        assertEquals(TrackChoice.Keep, chooseAudio(TrackPreference(audio = "rus"), audio))
    }

    @Test
    fun languageCodesMatchAcrossForms() {
        assertTrue(sameLanguage("en", "eng"))
        assertTrue(sameLanguage("en-US", "en"))
        assertTrue(sameLanguage("EN_gb", "eng"))
        assertTrue(sameLanguage("fre", "fr"))
        assertTrue(sameLanguage("ger", "deu"))
        assertTrue(sameLanguage("pt-br", "por"))
        assertTrue(sameLanguage("iw", "heb"))
        assertTrue(sameLanguage("in", "id"))
        assertTrue(sameLanguage("nb", "no"))
        assertTrue(sameLanguage("nob", "nor"))
        assertFalse(sameLanguage("en", "es"))
        assertFalse(sameLanguage("und", "und"))
        assertFalse(sameLanguage(null, null))
        assertNull(languageBase(""))
    }

    @Test
    fun picksRoundTrip() {
        val pick = TrackPick(audio = "en", subtitlesOff = true)
        assertEquals(pick, TrackPick.decode(pick.encode()))
        assertEquals(TrackPick(subtitle = "pt-br"), TrackPick.decode(TrackPick(subtitle = "pt-br").encode()))
        assertNull(TrackPick().encode())
        assertNull(TrackPick.decode(null))
    }
}
