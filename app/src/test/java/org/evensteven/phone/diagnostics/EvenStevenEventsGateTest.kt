package org.evensteven.phone.diagnostics

import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pref-gate coverage for the app-side emitter: press/text consult the
 * installed gate provider per emission, so a flipped-off debug switch
 * silences presses even when the dispatcher itself is enabled.
 */
class EvenStevenEventsGateTest {

    private val recorded = mutableListOf<EvenStevenEvent>()

    @Before
    fun setUp() {
        EvenStevenEvents.clear()
        EvenStevenEvents.sinkOverride = EvenStevenEventSink { recorded += it }
        EvenStevenEvents.setEnabled(true)
        EvenStevenEvents.monoClockForTest = { 0L }
    }

    @After
    fun tearDown() {
        EvenStevenEvents.sinkOverride = null
        EvenStevenEvents.monoClockForTest = null
        EvenStevenEvents.gateProvider = { false }
        EvenStevenEvents.setEnabled(false)
        EvenStevenEvents.clear()
    }

    @Test
    fun press_with_gate_off_emits_nothing() {
        EvenStevenEvents.gateProvider = { false }
        val result = EvenStevenEvents.press("gate_test_tag", before = "off")
        assertNull(result)
        assertEquals(0, recorded.size)
        assertTrue(EvenStevenEvents.recentEventsJson().contains("gate_test_tag").not())
    }

    @Test
    fun press_with_gate_on_emits_exactly_once() {
        EvenStevenEvents.gateProvider = { true }
        val result = EvenStevenEvents.press("gate_test_tag", before = "off", after = "on")
        assertNotNull(result)
        assertEquals(1, recorded.size)
        assertEquals("gate_test_tag", (recorded[0] as EvenStevenEvent.Press).tag)
    }

    @Test
    fun text_with_gate_off_emits_nothing() {
        EvenStevenEvents.gateProvider = { false }
        val result = EvenStevenEvents.text("toast", "hello")
        assertNull(result)
        assertEquals(0, recorded.size)
    }

    @Test
    fun switch_flipped_off_silences_the_very_next_emission() {
        EvenStevenEvents.gateProvider = { true }
        EvenStevenEvents.setEnabled(true)
        assertNotNull(EvenStevenEvents.press("gate_test_tag"))
        assertEquals(1, recorded.size)

        // The master switch flipped off re-syncs the emitter flag (#624 HOLD:
        // auto-off must silence immediately, not on the next tick).
        EvenStevenEvents.setEnabled(false)
        assertNull(EvenStevenEvents.press("gate_test_tag"))
        assertEquals(1, recorded.size)
        assertNull(EvenStevenEvents.text("toast", "hello"))
        assertEquals(1, recorded.size)
    }
}
