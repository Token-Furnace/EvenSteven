package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 D4 call-start race: a Bluetooth apply that finds Android's
 * communication device not (yet) Bluetooth must re-assert SCO before the
 * SDK applies, in every cycle state. The D1 leave/return rule
 * ([BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice]) is
 * unchanged; D4 is the additive observation rule
 * ([BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth]).
 */
class BluetoothAudioRouteCallStartPolicyTest {

    private val allRoutes = AudioRoute.values().toList()

    @Test
    fun d4_reassert_whenCommNotBluetooth_inEveryCycle() {
        // The observation rule is cycle-independent: the same comm-device
        // reading decides in NEVER (call-start Telecom echo), ON_BLUETOOTH
        // (repeated echo / SCO dropped under a live BT route) and
        // LEFT_BLUETOOTH (D1's return case, where both rules agree).
        for (cycle in BluetoothAudioRoutePolicy.Cycle.values()) {
            assertTrue(
                "cycle=$cycle",
                BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                    appliedIsBluetooth = true,
                    commDeviceIsBluetooth = false
                )
            )
            assertTrue(
                "cycle=$cycle",
                BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                    AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
                )
            )
        }
    }

    @Test
    fun d4_carriesCallStartWhereD1RuleAloneWouldSkip() {
        // Pins the exact D4 gap: at call start the cycle is NEVER, so the
        // D1-only rule deliberately does not re-assert (first-time Bluetooth
        // left to Telecom). With the comm device not Bluetooth, D4 must.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(
                AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.NEVER
            )
        )
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
            )
        )
        // Same for the repeated-echo state ON_BLUETOOTH.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(
                AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH
            )
        )
    }

    @Test
    fun d4_booleanFormTiesAudioRouteEnum() {
        for (route in allRoutes) {
            assertEquals(
                "route=$route",
                route == AudioRoute.BLUETOOTH,
                BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                    route, commDeviceIsBluetooth = false
                )
            )
        }
    }

    @Test
    fun d4_noReassert_whenCommAlreadyBluetooth_everyCycle() {
        // Loop closure: once SCO is live nothing re-asserts, so a
        // device-changed event after a successful re-assert cannot
        // re-trigger itself.
        for (cycle in BluetoothAudioRoutePolicy.Cycle.values()) {
            assertFalse(
                "cycle=$cycle",
                BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                    appliedIsBluetooth = true,
                    commDeviceIsBluetooth = true
                )
            )
        }
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
    }

    @Test
    fun d4_noReassert_nonBluetoothRoute_everyCommAndCycle() {
        for (cycle in BluetoothAudioRoutePolicy.Cycle.values()) {
            for (route in allRoutes.filter { it != AudioRoute.BLUETOOTH }) {
                for (comm in listOf(true, false)) {
                    assertFalse(
                        "cycle=$cycle route=$route comm=$comm",
                        BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                            route, commDeviceIsBluetooth = comm
                        )
                    )
                }
            }
        }
    }

    @Test
    fun d4_nonBluetoothRouteWithStaleBtComm_staysReleasePathOwnership() {
        // A wired/speaker route with a stale Bluetooth comm device must NOT
        // re-assert Bluetooth; the release path owns clearing it. Cross-pin
        // both policies so they cannot silently swap responsibilities.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.WIRED_HEADSET, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.SPEAKER, commDeviceIsBluetooth = true
            )
        )
        assertTrue(
            SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(
                AudioRoute.SPEAKER, commDeviceIsBluetooth = true
            )
        )
        assertTrue(
            SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(
                AudioRoute.WIRED_HEADSET, commDeviceIsBluetooth = true
            )
        )
    }

    @Test
    fun d4_fullLifecycle_deadCommReasserts_thenLiveCommStops() {
        // Call start on Bluetooth with SCO not yet up: re-assert required.
        var cycle = BluetoothAudioRoutePolicy.Cycle.NEVER
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
            )
        )
        cycle = BluetoothAudioRoutePolicy.settledCycle(
            cycle, appliedIsBluetooth = true, reassertAccepted = true
        )
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, cycle)
        // SCO now live: no further re-assert (event seam must go quiet).
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
        // Switch away and back with a dead comm link: D4 (and D1) re-assert.
        cycle = BluetoothAudioRoutePolicy.nextCycle(cycle, AudioRoute.SPEAKER)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, cycle)
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDeviceWhenCommNotBluetooth(
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
            )
        )
    }

    @Test
    fun d4_eventReapplyDisarmsDelayedRetry() {
        // The callback-driven re-apply runs with mayRetry=false; the delayed
        // retry policy must therefore never schedule from it (no timer loop
        // on top of the one-shot event healing).
        assertFalse(
            BluetoothRetryPolicy.shouldScheduleRetry(
                AudioRoute.BLUETOOTH, mayRetry = false, keyActive = true
            )
        )
        assertTrue(
            BluetoothRetryPolicy.shouldScheduleRetry(
                AudioRoute.BLUETOOTH, mayRetry = true, keyActive = true
            )
        )
    }
}
