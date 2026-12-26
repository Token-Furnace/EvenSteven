package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #56 slice 7 decision table for [bluetoothRoutePermitted]: granted/denied x
 * Bluetooth / non-BT. The app floor is 33 (#851), so the former API < 31
 * no-op row is gone. Trivial-honest: the predicate is a two-way OR; the wiring
 * (tap-time check, refusal before dispatch) is pinned separately in
 * BluetoothRouteDenialWiringTest because that is where the risk lives.
 */
class BluetoothRoutePermissionTest {

    @Test
    fun bluetooth_denied_refused() {
        assertFalse(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, bluetoothConnectGranted = false)
        )
    }

    @Test
    fun bluetooth_granted_permitted() {
        assertTrue(
            bluetoothRoutePermitted(AudioRoute.BLUETOOTH, bluetoothConnectGranted = true)
        )
    }

    @Test
    fun nonBluetooth_neverConsultPermission() {
        for (route in listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.WIRED_HEADSET)) {
            assertTrue(
                bluetoothRoutePermitted(route, bluetoothConnectGranted = false)
            )
            assertTrue(
                bluetoothRoutePermitted(route, bluetoothConnectGranted = true)
            )
        }
    }
}
