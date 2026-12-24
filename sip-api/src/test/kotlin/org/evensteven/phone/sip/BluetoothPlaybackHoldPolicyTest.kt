package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #831 outgoing earpiece leak: the playback hold arms only when a
 * headset is really wanted (permission + SCO device available), its
 * audio link is not yet connected, and the call is not an emergency
 * call; it expires at the limit. These pins fail without the policy
 * functions (compile) and pin each arm condition.
 */
class BluetoothPlaybackHoldPolicyTest {

    @Test
    fun wantedNeedsPermissionAndScoDevice() {
        assertTrue(BluetoothAudioRoutePolicy.bluetoothWantedForHold(true, true))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(false, true))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(true, false))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(false, false))
    }

    @Test
    fun holdArmsOnlyWhenWantedLinkDownAndNotEmergency() {
        // Wanted, link still connecting, ordinary call: hold.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldHoldPlaybackAtCallStart(
                bluetoothWanted = true, headsetAudioConnected = false, emergencyCall = false
            )
        )
        // Link already up: no silence window at all.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldHoldPlaybackAtCallStart(
                bluetoothWanted = true, headsetAudioConnected = true, emergencyCall = false
            )
        )
        // No headset wanted: never hold.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldHoldPlaybackAtCallStart(
                bluetoothWanted = false, headsetAudioConnected = false, emergencyCall = false
            )
        )
        // Emergency calls are never held.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldHoldPlaybackAtCallStart(
                bluetoothWanted = true, headsetAudioConnected = false, emergencyCall = true
            )
        )
    }

    @Test
    fun limitIsWithinOneToOneAndHalfSecondsAndExpiresOnBoundary() {
        val limit = BluetoothAudioRoutePolicy.PLAYBACK_HOLD_LIMIT_MS
        assertTrue(limit in 1000..1500)
        assertFalse(BluetoothAudioRoutePolicy.playbackHoldExpired(limit - 1))
        assertTrue(BluetoothAudioRoutePolicy.playbackHoldExpired(limit))
        assertTrue(BluetoothAudioRoutePolicy.playbackHoldExpired(limit + 5000))
        assertEquals(100L, BluetoothAudioRoutePolicy.PLAYBACK_HOLD_POLL_MS)
    }

    @Test
    fun dialAssertRunsOnlyWhenWantedAndCommNotAlreadyBluetooth() {
        assertTrue(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = false, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = true, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = false, commDeviceIsBluetooth = false, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = false, scoDeviceAvailable = false
            )
        )
    }
}
