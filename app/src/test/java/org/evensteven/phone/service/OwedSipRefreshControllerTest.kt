package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwedSipRefreshControllerTest {
    @Test
    fun closedGateSkipsEffectsThenOpenGateReleasesCoalescedRequestsOnce() {
        val controller = OwedSipRefreshController()
        val effects = mutableListOf<OwedSipRefreshController.Pending>()
        controller.defer(networkReturn = false)
        controller.defer(networkReturn = true)

        assertFalse(controller.release(gateOpen = false, effect = { effects += it }))
        assertTrue(controller.hasPending)
        assertTrue(effects.isEmpty())

        assertTrue(controller.release(gateOpen = true, effect = { effects += it }))
        assertEquals(
            listOf(OwedSipRefreshController.Pending(appRefresh = true, networkReturn = true)),
            effects,
        )
        assertFalse(controller.hasPending)
        assertFalse(controller.release(gateOpen = true, effect = { effects += it }))
        assertEquals(1, effects.size)
    }

    @Test
    fun timerFReleaseRunsOwedEffectEvenWhenProductionGateWasClosed() {
        val controller = OwedSipRefreshController()
        val effects = mutableListOf<OwedSipRefreshController.Pending>()
        controller.defer(networkReturn = false)

        assertFalse(controller.release(gateOpen = false, effect = { effects += it }))
        // Production's Timer-F path passes gateOpen=true after the cap.
        assertTrue(controller.release(gateOpen = true, effect = { effects += it }))
        assertEquals(1, effects.size)
        assertFalse(controller.hasPending)
    }
}
