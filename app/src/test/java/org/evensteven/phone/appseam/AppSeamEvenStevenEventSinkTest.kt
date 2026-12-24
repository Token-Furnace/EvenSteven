package org.evensteven.phone.appseam

import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * #20 slice 4: the app-side sink impl delegates to [EvenStevenEvents] with
 * identical kind/text/category/screen semantics — through the seam fake's
 * recording sink the emissions (and the master-switch gate branches) must be
 * byte-identical to the direct calls screens made before.
 */
class AppSeamEvenStevenEventSinkTest {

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
    fun text_through_sink_keeps_kind_text_and_default_app_screen() {
        EvenStevenEvents.gateProvider = { true }
        val result = AppSeamEvenStevenEventSink.text(kind = "toast", text = "hello")
        assertEquals(1, recorded.size)
        val event = recorded.single() as EvenStevenEvent.Text
        assertEquals("toast", event.kind)
        assertEquals("hello", event.text)
        assertEquals("app", event.screen)
        assertEquals(event, result)
    }

    @Test
    fun text_explicit_screen_through_sink_stays_verbatim() {
        EvenStevenEvents.gateProvider = { true }
        AppSeamEvenStevenEventSink.text(kind = "status_line", text = "Active", screen = "incall")
        val event = recorded.single() as EvenStevenEvent.Text
        assertEquals("status_line", event.kind)
        assertEquals("incall", event.screen)
    }

    @Test
    fun press_through_sink_keeps_tag_and_default_incall_screen() {
        EvenStevenEvents.gateProvider = { true }
        AppSeamEvenStevenEventSink.press("incall_tag", before = "phase=ACTIVE")
        val event = recorded.single() as EvenStevenEvent.Press
        assertEquals("incall_tag", event.tag)
        assertEquals("incall", event.screen)
        assertEquals("phase=ACTIVE", event.before)
        assertNull(event.after)
        assertNull(event.key)
    }

    @Test
    fun press_optional_args_through_sink_stay_verbatim() {
        EvenStevenEvents.gateProvider = { true }
        AppSeamEvenStevenEventSink.press("t", before = "b", after = "a", key = "key", screen = "settings")
        val event = recorded.single() as EvenStevenEvent.Press
        assertEquals("t", event.tag)
        assertEquals("b", event.before)
        assertEquals("a", event.after)
        assertEquals("key", event.key)
        assertEquals("settings", event.screen)
    }

    @Test
    fun gate_off_through_sink_emits_nothing() {
        EvenStevenEvents.gateProvider = { false }
        assertNull(AppSeamEvenStevenEventSink.press("tag"))
        assertNull(AppSeamEvenStevenEventSink.text(kind = "toast", text = "x"))
        assertEquals(0, recorded.size)
    }

    @Test
    fun master_switch_off_through_sink_drops() {
        EvenStevenEvents.gateProvider = { true }
        EvenStevenEvents.setEnabled(false)
        assertNull(AppSeamEvenStevenEventSink.press("tag"))
        assertNull(AppSeamEvenStevenEventSink.text(kind = "toast", text = "x"))
        assertEquals(0, recorded.size)
        EvenStevenEvents.setEnabled(true)
        AppSeamEvenStevenEventSink.text(kind = "toast", text = "back")
        assertEquals(1, recorded.size)
    }

    @Test
    fun dispatcher_through_sink_is_the_live_emitter() {
        EvenStevenEvents.gateProvider = { true }
        val dispatcher = AppSeamEvenStevenEventSink.dispatcher
        dispatcher.press(tag = "incall_dtmf_key", screen = "incall", key = "key")
        assertEquals(1, recorded.size)
        val event = recorded.single() as EvenStevenEvent.Press
        assertEquals("incall_dtmf_key", event.tag)
        assertEquals("incall", event.screen)
    }
}
