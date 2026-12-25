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
    fun releaseNeedsProfileConnectedAndReallyRouted() {
        // S25 proof case: profile connected at 369 ms, output routed at
        // 491 ms — releasing on the first alone leaked ~50 ms.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = true, outputIsBluetooth = false
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = false, outputIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = false, outputIsBluetooth = false
            )
        )
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = true, outputIsBluetooth = true, commDeviceIsBluetooth = true
            )
        )
        // Android comm device not actually on Bluetooth yet: no release
        // even with profile connected and SDK output selected (S25
        // silent-by-luck gaps 114/127 ms on 2216aaf7c6).
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = true, outputIsBluetooth = true, commDeviceIsBluetooth = false
            )
        )
        // Routed settle: 199 ms sustained is not enough, 200 ms is.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = true, outputIsBluetooth = true,
                commDeviceIsBluetooth = true, routedForMs = 199L
            )
        )
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = true, outputIsBluetooth = true,
                commDeviceIsBluetooth = true,
                routedForMs = BluetoothAudioRoutePolicy.PLAYBACK_HOLD_SETTLE_MS
            )
        )
        // LE Audio: profile never reports audio-connected; the BLE comm
        // device plus routed output releases instead of the limit.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = false, outputIsBluetooth = true,
                commDeviceIsBleHeadset = true, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReleasePlaybackHold(
                headsetAudioConnected = false, outputIsBluetooth = false, commDeviceIsBleHeadset = true
            )
        )
    }

    @Test
    fun limitIsWithinOneToOneAndHalfSecondsAndExpiresOnBoundary() {
        val limit = BluetoothAudioRoutePolicy.PLAYBACK_HOLD_LIMIT_MS
        // Worst connected (~1008 ms) + worst output lag (357 ms) + poll
        // headroom; pinned so the fit is deliberate, not drifted.
        assertEquals(1600L, limit)
        assertEquals(200L, BluetoothAudioRoutePolicy.PLAYBACK_HOLD_SETTLE_MS)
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
