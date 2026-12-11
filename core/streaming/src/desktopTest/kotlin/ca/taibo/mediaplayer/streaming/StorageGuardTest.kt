package ca.taibo.mediaplayer.streaming

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StorageGuardTest {
    private var free: Long? = 500
    private val guard = StorageGuard({ free }, lowBytes = 100, okBytes = 200)

    @Test
    fun turnsLowBelowTheFloorAndBackOnlyAboveTheResumeMark() {
        guard.check()
        assertFalse(guard.low.value)
        free = 99
        guard.check()
        assertTrue(guard.low.value)
        free = 150
        guard.check()
        assertTrue(guard.low.value)
        free = 200
        guard.check()
        assertFalse(guard.low.value)
    }

    @Test
    fun anUnknownAmountChangesNothing() {
        free = 50
        guard.check()
        free = null
        guard.check()
        assertTrue(guard.low.value)
    }
}