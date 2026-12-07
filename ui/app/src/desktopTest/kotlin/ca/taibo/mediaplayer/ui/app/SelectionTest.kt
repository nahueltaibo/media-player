package ca.taibo.mediaplayer.ui.app

import androidx.compose.ui.state.ToggleableState
import ca.taibo.mediaplayer.model.Episode
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Movie
import ca.taibo.mediaplayer.ui.design.SelectGesture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SelectionTest {
    private val show = MediaId("local:show:s")
    private val episodes = (1..5).map { Episode(MediaId("local:episode:$it"), "Episode $it", show, 1, it) }

    private fun selection() = Selection().apply { all = episodes }

    private fun picked(s: Selection) = s.items.map { (it as Episode).episodeNumber }

    @Test
    fun a_pick_toggles_and_nothing_picked_means_not_selecting() {
        val s = selection()
        assertNull(s.mark(episodes[0].id))
        s.pick(episodes[1], SelectGesture.Toggle)
        assertTrue(s.active)
        assertEquals(true, s.mark(episodes[1].id))
        assertEquals(false, s.mark(episodes[0].id))
        s.pick(episodes[1], SelectGesture.Toggle)
        assertFalse(s.active)
    }

    @Test
    fun shift_picks_the_run_from_the_last_pick_either_way() {
        val s = selection()
        s.pick(episodes[3], SelectGesture.Toggle)
        s.pick(episodes[1], SelectGesture.Range)
        assertEquals(listOf(4, 2, 3), picked(s))
        s.pick(episodes[4], SelectGesture.Range)
        assertEquals(listOf(4, 2, 3, 5), picked(s))
    }

    @Test
    fun shift_with_nothing_to_run_from_picks_just_the_one() {
        val s = Selection()
        s.pick(episodes[2], SelectGesture.Range)
        assertEquals(listOf(3), picked(s))
    }

    @Test
    fun select_all_and_clear() {
        val s = selection()
        s.pick(episodes[0], SelectGesture.Toggle)
        assertFalse(s.allPicked)
        s.selectAll()
        assertEquals(5, s.size)
        assertTrue(s.allPicked)
        s.clear()
        assertFalse(s.active)
    }

    @Test
    fun the_all_box_selects_all_then_none() {
        val s = selection()
        assertEquals(ToggleableState.Off, s.allState)
        s.pick(episodes[2], SelectGesture.Toggle)
        assertEquals(ToggleableState.Indeterminate, s.allState)
        s.toggleAll()
        assertEquals(ToggleableState.On, s.allState)
        assertEquals(5, s.size)
        s.toggleAll()
        assertFalse(s.active)
        assertEquals(ToggleableState.Off, s.allState)
    }

    @Test
    fun only_what_streams_can_be_downloaded() {
        val local = episodes[0]
        val tmdb = Episode(MediaId("tmdb:episode:1:1:1"), "Pilot", MediaId("tmdb:show:1"), 1, 1)
        assertNull(offlineKeyOf(local))
        assertEquals("tmdb:episode:1:1:1", offlineKeyOf(tmdb))
        assertNull(offlineKeyOf(Movie(MediaId("local:movie:m"), "M")))
        assertEquals("tmdb:movie:5", offlineKeyOf(Movie(MediaId("tmdb:movie:5"), "M")))
    }

    @Test
    fun messages_count_what_was_picked() {
        assertEquals("3 episodes", whatOfMany(episodes.take(3)))
        assertEquals("“Episode 1”", whatOfMany(episodes.take(1)))
        assertEquals("2 items", whatOfMany(listOf(episodes[0], Movie(MediaId("local:movie:m"), "M"))))
    }
}
