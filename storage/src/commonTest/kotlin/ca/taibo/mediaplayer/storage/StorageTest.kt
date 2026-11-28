package ca.taibo.mediaplayer.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StorageTest {
    private val mb = 1_000_000L

    private fun file(name: String, size: Long, plays: Int, last: Long? = null, added: Long = 0) =
        StoredDownload(name, size * mb, plays, last, added)

    @Test
    fun keepAllNeverEvicts() {
        assertTrue(pickEvictions(listOf(file("a", 50, 0)), StorageMode.KeepAll, 10 * mb).isEmpty())
    }

    @Test
    fun leastPlayedGoFirstThenLeastRecent() {
        val downloads = listOf(
            file("loved", 10, plays = 9),
            file("old-once", 10, plays = 1, last = 100),
            file("new-once", 10, plays = 1, last = 900),
            file("never", 10, plays = 0, added = 5),
        )
        val evicted = pickEvictions(downloads, StorageMode.FitCap(45 * mb), incomingBytes = 20 * mb)
        assertEquals(listOf("never", "old-once"), evicted.map { it.path })
    }

    @Test
    fun nothingGoesWhenItFits() {
        assertTrue(pickEvictions(listOf(file("a", 10, 0)), StorageMode.FitCap(30 * mb), 10 * mb).isEmpty())
    }

    @Test
    fun refusesFilesBiggerThanTheCap() {
        assertFailsWith<DoesNotFitException> { pickEvictions(emptyList(), StorageMode.FitCap(5 * mb), 6 * mb) }
    }

    @Test
    fun namesAreSafeOnEveryFileSystem() {
        assertEquals("AC_DC", safeName("AC/DC"))
        assertEquals("What_", safeName("What?"))
    }
}
