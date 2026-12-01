package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.openMediaLibrary
import ca.taibo.mediaplayer.engine.NetworkHealth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamGateTest {
    private val engine = FakeStreaming()
    private val gate = StreamGate(openMediaLibrary(null), engine, MutableStateFlow(false))

    private fun health(state: String, allowed: Boolean) = NetworkHealth("socks5", state, null, null, allowed, !allowed)

    @Test
    fun itStartsClosedAndStaysClosedWhenTheEngineDoesntAnswer() {
        assertTrue(gate.held.value)
        assertFalse(gate.trafficAllowed.value)
        engine.health = null
        gate.poll()
        assertTrue(gate.held.value)
        assertFalse(gate.trafficAllowed.value)
    }

    @Test
    fun connectingHidesNothingButKeepsBackgroundWorkOff() {
        engine.health = health("connecting", allowed = false)
        gate.poll()
        assertFalse(gate.held.value)
        assertFalse(gate.trafficAllowed.value)

        engine.health = health("connected", allowed = true)
        gate.poll()
        assertFalse(gate.held.value)
        assertTrue(gate.trafficAllowed.value)

        engine.health = health("blocked", allowed = false)
        gate.poll()
        assertTrue(gate.held.value)
        assertFalse(gate.trafficAllowed.value)
    }

    @Test
    fun oneFailedCheckKeepsTheListsButStopsBackgroundWork() {
        engine.health = health("connected", allowed = true)
        gate.poll()
        engine.health = null
        gate.poll()
        assertFalse(gate.held.value)
        assertFalse(gate.trafficAllowed.value)
    }
}
