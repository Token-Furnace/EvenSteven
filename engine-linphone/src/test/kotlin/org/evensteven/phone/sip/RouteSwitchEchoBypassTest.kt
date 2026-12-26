package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSwitchEchoBypassTest {
    private val timers = mutableListOf<() -> Unit>()
    private val bypass = RouteSwitchEchoBypass { delayMs, task ->
        assertEquals(RouteSwitchEchoBypass.HOLD_MS, delayMs)
        timers += task
    }
    private var enabled = true
    private var alive = true

    private fun change() = bypass.onRouteChange("call", { enabled }, { enabled = it }, { alive })

    @Test
    fun offDuringTheChangeAndBackOnAfterwards() {
        change()
        assertFalse(enabled)
        timers.single()()
        assertTrue(enabled)
    }

    @Test
    fun quickSecondChangeExtendsTheBypass() {
        change()
        change()
        timers[0]()
        assertFalse(enabled)
        timers[1]()
        assertTrue(enabled)
    }

    @Test
    fun cancellationThatWasOffStaysOff() {
        enabled = false
        change()
        assertTrue(timers.isEmpty())
        assertFalse(enabled)
    }

    @Test
    fun endedCallIsNotTouched() {
        change()
        alive = false
        timers.single()()
        assertFalse(enabled)
    }
}
