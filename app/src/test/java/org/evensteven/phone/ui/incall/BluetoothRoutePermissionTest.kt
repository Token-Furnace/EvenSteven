package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #56 slice 7 decision table for [bluetoothRoutePermitted]: granted/denied x
 * API < 31 / API 31+ x Bluetooth / non-BT. Trivial-honest: the predicate is a
 * three-way OR; the wiring (tap-time check, refusal before dispatch) is pinned
 * separately in BluetoothRouteDenialWiringTest because that is where the risk
 * lives.
 */
class BluetoothRoutePermissionTest {

    @Test
    fun bluetooth_deniedOn31Plus_refused() {
        assertFalse(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, sdkAtLeast31 = true, bluetoothConnectGranted = false)
        )
    }

    @Test
    fun bluetooth_grantedOn31Plus_permitted() {
        assertTrue(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, sdkAtLeast31 = true, bluetoothConnectGranted = true)
        )
    }

    @Test
    fun bluetooth_below31_noopRegardlessOfGrant() {
        // API < 31 has no BLUETOOTH_CONNECT: treated as granted, matching
        // MainPermissionDecisions startup gating (requested only on 31+).
        assertTrue(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, sdkAtLeast31 = false, bluetoothConnectGranted = false)
        )
        assertTrue(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, sdkAtLeast31 = false, bluetoothConnectGranted = true)
        )
    }

    @Test
    fun nonBluetooth_neverConsultPermission() {
        for (route in listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.WIRED_HEADSET)) {
            assertTrue(
                bluetoothRoutePermitted(route, sdkAtLeast31 = true, bluetoothConnectGranted = false)
            )
            assertTrue(
                bluetoothRoutePermitted(route, sdkAtLeast31 = true, bluetoothConnectGranted = true)
            )
            assertTrue(
                bluetoothRoutePermitted(route, sdkAtLeast31 = false, bluetoothConnectGranted = false)
            )
        }
    }
}
