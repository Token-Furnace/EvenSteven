package org.evensteven.phone.telecom

import org.evensteven.phone.telecom.CellularAudioAssertPolicy.RouteClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CellularAudioAssertPolicyTest {

    private fun decide(
        route: RouteClass,
        isMuted: Boolean = false,
        bluetoothSupported: Boolean = false,
        userMuteToggled: Boolean = false,
        alreadyRepaired: Boolean = false
    ): CellularAudioAssertPolicy.Decision = CellularAudioAssertPolicy.decide(
        route = route,
        isMuted = isMuted,
        bluetoothSupported = bluetoothSupported,
        userMuteToggled = userMuteToggled,
        alreadyRepaired = alreadyRepaired
    )

    @Test
    fun cleanCallbackDoesNotConsumeAndDoesNotRepair() {
        val d = decide(route = RouteClass.EARPIECE, isMuted = false)
        assertFalse(d.needsRepair)
        assertFalse(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun wiredHeadsetExemptFromRouteReset() {
        val d = decide(route = RouteClass.WIRED_HEADSET, isMuted = false)
        assertFalse(d.resetRouteToEarpiece)
        assertFalse(d.needsRepair)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun speakerExemptFromRouteReset() {
        val d = decide(route = RouteClass.SPEAKER, isMuted = false)
        assertFalse(d.resetRouteToEarpiece)
        assertFalse(d.needsRepair)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun bluetoothRouteExemptFromRouteReset() {
        val d = decide(route = RouteClass.BLUETOOTH, isMuted = false)
        assertFalse(d.resetRouteToEarpiece)
        assertFalse(d.needsRepair)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun bluetoothSupportedExemptsUnknownRouteReset() {
        val d = decide(route = RouteClass.UNKNOWN, isMuted = false, bluetoothSupported = true)
        assertFalse(d.resetRouteToEarpiece)
        assertFalse(d.needsRepair)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun unknownRouteRepairedToEarpieceWhenBluetoothNotSupported() {
        val d = decide(route = RouteClass.UNKNOWN, isMuted = false, bluetoothSupported = false)
        assertTrue(d.resetRouteToEarpiece)
        assertFalse(d.clearMute)
        assertTrue(d.needsRepair)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun frameworkMuteClearedWhenNotUserToggled() {
        val d = decide(route = RouteClass.EARPIECE, isMuted = true, userMuteToggled = false)
        assertTrue(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun userToggledMuteNeverCleared() {
        val d = decide(route = RouteClass.EARPIECE, isMuted = true, userMuteToggled = true)
        assertFalse(d.clearMute)
        assertFalse(d.needsRepair)
        assertFalse(d.consumeAssert)
    }

    @Test
    fun userToggledMuteNeverClearedEvenWhenRouteNeedsRepair() {
        // User toggled mute but route is unknown: repair route, but do NOT unmute.
        val d = decide(
            route = RouteClass.UNKNOWN,
            isMuted = true,
            bluetoothSupported = false,
            userMuteToggled = true
        )
        assertFalse(d.clearMute)
        assertTrue(d.resetRouteToEarpiece)
        assertTrue(d.needsRepair)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun cleanCallbackDoesNotConsumeThenLaterTransientMuteIsRepairedOnce() {
        // First ACTIVE callback: clean (no mute, acceptable route) -> no repair, not consumed.
        val first = decide(route = RouteClass.EARPIECE, isMuted = false, alreadyRepaired = false)
        assertFalse(first.needsRepair)
        assertFalse(first.consumeAssert)

        // Later transient mute on same call: assert not consumed yet, so it can be repaired.
        val second = decide(route = RouteClass.EARPIECE, isMuted = true, alreadyRepaired = false)
        assertTrue(second.clearMute)
        assertTrue(second.consumeAssert)

        // After repair was consumed, further callbacks are no-ops.
        val third = decide(route = RouteClass.EARPIECE, isMuted = true, alreadyRepaired = true)
        assertFalse(third.needsRepair)
        assertFalse(third.clearMute)
        assertFalse(third.resetRouteToEarpiece)
        assertFalse(third.consumeAssert)
    }

    @Test
    fun alreadyRepairedIsNoOp() {
        val d = decide(
            route = RouteClass.UNKNOWN,
            isMuted = true,
            bluetoothSupported = false,
            userMuteToggled = false,
            alreadyRepaired = true
        )
        assertEquals(
            CellularAudioAssertPolicy.Decision(
                clearMute = false,
                resetRouteToEarpiece = false,
                consumeAssert = false
            ),
            d
        )
    }

    @Test
    fun mutedUnknownRouteRepairsBothWhenNotUserToggledAndNoBluetooth() {
        val d = decide(
            route = RouteClass.UNKNOWN,
            isMuted = true,
            bluetoothSupported = false,
            userMuteToggled = false
        )
        assertTrue(d.clearMute)
        assertTrue(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun mutedUnknownRouteClearsMuteOnlyWhenBluetoothSupported() {
        // BT supported means do not force route; but transient mute should still be cleared
        // (user did not toggle).
        val d = decide(
            route = RouteClass.UNKNOWN,
            isMuted = true,
            bluetoothSupported = true,
            userMuteToggled = false
        )
        assertTrue(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun wiredHeadsetWithFrameworkMuteClearsMuteButKeepsRoute() {
        val d = decide(route = RouteClass.WIRED_HEADSET, isMuted = true, userMuteToggled = false)
        assertTrue(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun speakerWithFrameworkMuteClearsMuteButKeepsRoute() {
        val d = decide(route = RouteClass.SPEAKER, isMuted = true, userMuteToggled = false)
        assertTrue(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    @Test
    fun bluetoothWithFrameworkMuteClearsMuteButKeepsRoute() {
        val d = decide(route = RouteClass.BLUETOOTH, isMuted = true, userMuteToggled = false)
        assertTrue(d.clearMute)
        assertFalse(d.resetRouteToEarpiece)
        assertTrue(d.consumeAssert)
    }

    // #177 residual: raw ROUTE_STREAMING (16) and ROUTE_WIRED_OR_EARPIECE (5)
    // are real routes; previously both classified as UNKNOWN and were
    // reset-eligible. They must keep their route like speaker/wired/BT.
    @Test
    fun streamingAndWiredOrEarpieceNeverReset() {
        for (route in listOf(RouteClass.STREAMING, RouteClass.WIRED_OR_EARPIECE)) {
            val d = decide(route = route, isMuted = false, bluetoothSupported = false)
            assertFalse("resetRoute $route", d.resetRouteToEarpiece)
            assertFalse("needsRepair $route", d.needsRepair)
            assertFalse("consumeAssert $route", d.consumeAssert)
        }
    }

    @Test
    fun exhaustiveDecisionMatrixMatchesContract() {
        for (route in RouteClass.entries) {
            for (isMuted in listOf(false, true)) {
                for (bluetoothSupported in listOf(false, true)) {
                    for (userMuteToggled in listOf(false, true)) {
                        for (alreadyRepaired in listOf(false, true)) {
                            val d = decide(
                                route = route,
                                isMuted = isMuted,
                                bluetoothSupported = bluetoothSupported,
                                userMuteToggled = userMuteToggled,
                                alreadyRepaired = alreadyRepaired
                            )
                            val expectedClear =
                                !alreadyRepaired && isMuted && !userMuteToggled
                            val expectedReset = !alreadyRepaired &&
                                route == RouteClass.UNKNOWN && !bluetoothSupported
                            val label = "$route muted=$isMuted bt=$bluetoothSupported " +
                                "userToggled=$userMuteToggled already=$alreadyRepaired"
                            assertEquals("clearMute $label", expectedClear, d.clearMute)
                            assertEquals("resetRoute $label", expectedReset, d.resetRouteToEarpiece)
                            assertEquals(
                                "consumeAssert $label",
                                expectedClear || expectedReset,
                                d.consumeAssert
                            )
                        }
                    }
                }
            }
        }
    }
}
