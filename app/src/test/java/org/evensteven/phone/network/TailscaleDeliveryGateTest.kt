package org.evensteven.phone.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TailscaleDeliveryGateTest {
    @Test
    fun absentBridgeIsUnavailableForEveryCombination() {
        assertEquals(
            TailscaleDeliveryGate.Decision.UNAVAILABLE,
            TailscaleDeliveryGate.decide(bridgePresent = false, enabled = false, alreadyRunning = false)
        )
        assertEquals(
            TailscaleDeliveryGate.Decision.UNAVAILABLE,
            TailscaleDeliveryGate.decide(bridgePresent = false, enabled = false, alreadyRunning = true)
        )
        assertEquals(
            TailscaleDeliveryGate.Decision.UNAVAILABLE,
            TailscaleDeliveryGate.decide(bridgePresent = false, enabled = true, alreadyRunning = false)
        )
        assertEquals(
            TailscaleDeliveryGate.Decision.UNAVAILABLE,
            TailscaleDeliveryGate.decide(bridgePresent = false, enabled = true, alreadyRunning = true)
        )
    }

    @Test
    fun presentDisabledBridgeSkipsDisabledForEveryRunningState() {
        assertEquals(
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.decide(bridgePresent = true, enabled = false, alreadyRunning = false)
        )
        assertEquals(
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.decide(bridgePresent = true, enabled = false, alreadyRunning = true)
        )
    }

    @Test
    fun presentEnabledIdleBridgeStarts() {
        assertEquals(
            TailscaleDeliveryGate.Decision.START,
            TailscaleDeliveryGate.decide(bridgePresent = true, enabled = true, alreadyRunning = false)
        )
    }

    @Test
    fun presentEnabledRunningBridgeSkipsRunning() {
        assertEquals(
            TailscaleDeliveryGate.Decision.SKIP_RUNNING,
            TailscaleDeliveryGate.decide(bridgePresent = true, enabled = true, alreadyRunning = true)
        )
    }

    @Test
    fun fullEightCombinationMatrix() {
        val matrix = listOf(
            Triple(false, false, false) to TailscaleDeliveryGate.Decision.UNAVAILABLE,
            Triple(false, false, true) to TailscaleDeliveryGate.Decision.UNAVAILABLE,
            Triple(false, true, false) to TailscaleDeliveryGate.Decision.UNAVAILABLE,
            Triple(false, true, true) to TailscaleDeliveryGate.Decision.UNAVAILABLE,
            Triple(true, false, false) to TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            Triple(true, false, true) to TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            Triple(true, true, false) to TailscaleDeliveryGate.Decision.START,
            Triple(true, true, true) to TailscaleDeliveryGate.Decision.SKIP_RUNNING
        )
        assertEquals(8, matrix.size)
        for ((input, expected) in matrix) {
            val (present, enabled, running) = input
            assertEquals(
                "present=$present enabled=$enabled running=$running",
                expected,
                TailscaleDeliveryGate.decide(present, enabled, running)
            )
        }
    }

    @Test
    fun blockedBoundariesNeverYieldStart() {
        for (present in listOf(false, true)) {
            for (enabled in listOf(false, true)) {
                for (running in listOf(false, true)) {
                    val decision = TailscaleDeliveryGate.decide(present, enabled, running)
                    if (!present || !enabled) {
                        assertNotEquals(
                            "present=$present enabled=$enabled running=$running",
                            TailscaleDeliveryGate.Decision.START,
                            decision
                        )
                    }
                    if (!present) {
                        assertEquals(
                            "present=$present enabled=$enabled running=$running",
                            TailscaleDeliveryGate.Decision.UNAVAILABLE,
                            decision
                        )
                    }
                    if (present && !enabled) {
                        assertEquals(
                            "present=$present enabled=$enabled running=$running",
                            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
                            decision
                        )
                    }
                }
            }
        }
    }
}
