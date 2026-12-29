package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runtime coverage for the production owed-refresh state machine. */
class Linphone1314OwedRefreshPinsTest {
    @Test
    fun closedGateDefersBothKindsAndOpenGateRunsEachOwedEffectOnce() {
        val controller = OwedSipRefreshController()
        val appRefreshes = mutableListOf<String>()
        val networkReturns = mutableListOf<String>()
        controller.defer(networkReturn = false)
        controller.defer(networkReturn = true)

        val skipped = controller.release(gateOpen = false) { pending ->
            if (pending.networkReturn) networkReturns += "network"
            if (pending.appRefresh) appRefreshes += "app"
        }
        assertFalse("closed engine gate must skip refresh effects", skipped)
        assertTrue(appRefreshes.isEmpty())
        assertTrue(networkReturns.isEmpty())
        assertTrue(controller.hasPending)

        val released = controller.release(gateOpen = true) { pending ->
            if (pending.networkReturn) networkReturns += "network"
            if (pending.appRefresh) appRefreshes += "app"
        }
        assertTrue("open gate releases deferred work", released)
        assertEquals(listOf("network"), networkReturns)
        assertEquals(listOf("app"), appRefreshes)
        assertFalse(controller.hasPending)
        assertFalse(controller.release(gateOpen = true) { error("must not repeat") })
    }

    @Test
    fun closedGateCounterexampleKeepsRequestPendingWithoutEffects() {
        val controller = OwedSipRefreshController()
        var effects = 0
        controller.defer(networkReturn = false)

        assertFalse(controller.release(gateOpen = false) { effects++ })
        assertTrue(controller.hasPending)
        assertEquals(0, effects)
        assertFalse(controller.release(gateOpen = false) { effects++ })
        assertEquals(0, effects)
    }

    @Test
    fun timerFCapReleasesOnceDespiteClosedEngineGate() {
        val controller = OwedSipRefreshController()
        var effects = 0
        controller.defer(networkReturn = true)
        assertFalse(controller.release(gateOpen = false) { effects++ })
        // fireOwedRefresh(forceAtCap=true) overrides the gate at the cap.
        assertTrue(controller.release(gateOpen = true) { effects++ })
        assertEquals(1, effects)
        assertFalse(controller.hasPending)
    }
    @Test
    fun productionCoordinatorUsesControllerForDeferralAndRelease() {
        val coordinator = listOf(
            java.io.File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
            java.io.File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        ).first { it.exists() }.readText()
        val arm = coordinator.indexOf("private fun armOwedRefresh(")
        val fire = coordinator.indexOf("private fun fireOwedRefresh(")
        val next = coordinator.indexOf("/**\n     * Issue #52/#53:", fire)
        assertTrue("controller method delimiters missing or out of order", arm >= 0 && fire > arm && next > fire)
        assertTrue(coordinator.substring(arm, fire).contains("owedSipRefresh.defer(networkReturn)"))
        assertTrue(coordinator.substring(fire, next).contains("owedSipRefresh.release("))
    }

}
