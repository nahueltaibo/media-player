package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.db.openMediaLibrary
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoplayNextTest {
    private val library = openMediaLibrary(null)

    @Test
    fun itsOnUntilTurnedOffAndStaysSo() {
        val setting = AutoplayNext(library)
        assertTrue(setting.get())
        setting.set(false)
        assertFalse(AutoplayNext(library).get())
        setting.set(true)
        assertTrue(AutoplayNext(library).get())
    }
}
