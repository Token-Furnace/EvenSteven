package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Matrix tests for [BluetoothAudioRoutePolicy] (#831 D1): the Bluetooth
 * leave/return cycle, release verdicts (including the observed
 * `released=false` then reacquire sequence), honest confirmation, and the
 * #576 notification semantics that must be preserved.
 */
class BluetoothAudioRoutePolicyTest {

    private val allRoutes = AudioRoute.values().toList()

    // ------------------------------------------------------------- cycle

    @Test
    fun nextCycle_bluetoothAlwaysEntersOnBluetooth() {
        for (current in BluetoothAudioRoutePolicy.Cycle.values()) {
            assertEquals(
                "current=$current",
                BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH,
                BluetoothAudioRoutePolicy.nextCycle(current, AudioRoute.BLUETOOTH)
            )
        }
    }

    @Test
    fun nextCycle_leavingBluetoothIsStickyUntilBluetoothReturns() {
        for (route in allRoutes.filter { it != AudioRoute.BLUETOOTH }) {
            assertEquals(
                "route=$route",
                BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH,
                BluetoothAudioRoutePolicy.nextCycle(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, route)
            )
            // Leaving again while already left changes nothing.
            assertEquals(
                "route=$route",
                BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH,
                BluetoothAudioRoutePolicy.nextCycle(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, route)
            )
            // Never been on Bluetooth: a non-Bluetooth apply is not a leave.
            assertEquals(
                "route=$route",
                BluetoothAudioRoutePolicy.Cycle.NEVER,
                BluetoothAudioRoutePolicy.nextCycle(BluetoothAudioRoutePolicy.Cycle.NEVER, route)
            )
        }
    }

    @Test
    fun nextCycle_booleanFormMatchesRouteForm() {
        for (current in BluetoothAudioRoutePolicy.Cycle.values()) {
            assertEquals(
                BluetoothAudioRoutePolicy.nextCycle(current, AudioRoute.BLUETOOTH),
                BluetoothAudioRoutePolicy.nextCycle(current, appliedIsBluetooth = true)
            )
            assertEquals(
                BluetoothAudioRoutePolicy.nextCycle(current, AudioRoute.SPEAKER),
                BluetoothAudioRoutePolicy.nextCycle(current, appliedIsBluetooth = false)
            )
        }
    }

    @Test
    fun nextCycle_fullSwitchAwayAndBack() {
        var cycle = BluetoothAudioRoutePolicy.Cycle.NEVER
        cycle = BluetoothAudioRoutePolicy.nextCycle(cycle, AudioRoute.BLUETOOTH)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, cycle)
        cycle = BluetoothAudioRoutePolicy.nextCycle(cycle, AudioRoute.SPEAKER)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, cycle)
        // The reacquire decision is made BEFORE the Bluetooth apply.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, cycle)
        )
        cycle = BluetoothAudioRoutePolicy.nextCycle(cycle, AudioRoute.BLUETOOTH)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, cycle)
        // A second switch away and back must re-assert again.
        cycle = BluetoothAudioRoutePolicy.nextCycle(cycle, AudioRoute.EARPIECE)
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, cycle)
        )
    }

    @Test
    fun settledCycle_failedReassertStaysLeftForRetry() {
        // Accepted re-assert returns to ON.
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, true, true))
        // Refused re-assert keeps LEFT so the next Bluetooth request retries.
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, true, false))
        // Leaving Bluetooth is unaffected by the re-assert flag.
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, false, false))
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, false, false))
        // First-time Bluetooth has nothing to retry.
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.NEVER, true, false))
    }

    @Test
    fun observedDefectSequence_releasedFalseThenReacquire() {
        // Call confirmed on Bluetooth first.
        var cycle = BluetoothAudioRoutePolicy.settledCycle(BluetoothAudioRoutePolicy.Cycle.NEVER, appliedIsBluetooth = true, reassertAccepted = false)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, cycle)
        // Switch to Speaker: the API reported released=false AND the post read
        // still saw a Bluetooth comm device -> STUCK, no SDK notification.
        val stuck = BluetoothAudioRoutePolicy.releaseOutcome(
            AudioRoute.SPEAKER, commDeviceWasBluetooth = true, commDeviceStillBluetooth = true
        )
        assertEquals(BluetoothAudioRoutePolicy.Release.STUCK, stuck)
        assertFalse(BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(stuck))
        cycle = BluetoothAudioRoutePolicy.settledCycle(cycle, appliedIsBluetooth = false, reassertAccepted = false)
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, cycle)
        // Switch BACK to Bluetooth: sco re-assert is required. A refused
        // re-assert keeps LEFT so the Telecom echo retries; an accepted one
        // returns to ON.
        assertTrue(BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, cycle))
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(cycle, true, reassertAccepted = false))
        assertEquals(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, BluetoothAudioRoutePolicy.settledCycle(cycle, true, reassertAccepted = true))

        // Variant: released=false but the platform actually moved off BT. The
        // move is the truth (RELEASED -> notify), and the reacquire still runs.
        val moved = BluetoothAudioRoutePolicy.releaseOutcome(
            AudioRoute.SPEAKER, commDeviceWasBluetooth = true, commDeviceStillBluetooth = false
        )
        assertEquals(BluetoothAudioRoutePolicy.Release.RELEASED, moved)
        assertTrue(BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(moved))
        assertEquals(BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, BluetoothAudioRoutePolicy.nextCycle(BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH, appliedIsBluetooth = false))
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(
                AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH
            )
        )
    }

    // --------------------------------------------------------- reacquire

    @Test
    fun shouldReassert_onlyBluetoothAfterLeave() {
        assertTrue(BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH))
        assertFalse(BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH))
        assertFalse(BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.NEVER))
        for (route in allRoutes.filter { it != AudioRoute.BLUETOOTH }) {
            assertFalse(
                "route=$route",
                BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(route, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH)
            )
        }
    }

    // ----------------------------------------------------------- release

    @Test
    fun releaseOutcome_trustsPostReadNotApiReturnValue() {
        // The observed defect: the API reported released=false but the
        // comm device did move - the move is the truth.
        assertEquals(BluetoothAudioRoutePolicy.Release.RELEASED, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.SPEAKER, true, false))
        // released=false and still Bluetooth: stuck, report honestly.
        assertEquals(BluetoothAudioRoutePolicy.Release.STUCK, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.SPEAKER, true, true))
        // Nothing to release.
        assertEquals(BluetoothAudioRoutePolicy.Release.NOT_NEEDED, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.SPEAKER, false, false))
        // A Bluetooth request never releases.
        assertEquals(BluetoothAudioRoutePolicy.Release.NOT_NEEDED, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.BLUETOOTH, true, true))
        // Earpiece takes the same non-Bluetooth path.
        assertEquals(BluetoothAudioRoutePolicy.Release.STUCK, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.EARPIECE, true, true))
        assertEquals(BluetoothAudioRoutePolicy.Release.RELEASED, BluetoothAudioRoutePolicy.releaseOutcome(AudioRoute.EARPIECE, true, false))
    }

    @Test
    fun releaseAttempted_onlyWhenNeeded() {
        assertFalse(BluetoothAudioRoutePolicy.Release.NOT_NEEDED.attempted)
        assertTrue(BluetoothAudioRoutePolicy.Release.RELEASED.attempted)
        assertTrue(BluetoothAudioRoutePolicy.Release.STUCK.attempted)
    }

    @Test
    fun shouldNotifyAudioRouteChanged_preserves576Semantics() {
        assertTrue(BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(BluetoothAudioRoutePolicy.Release.RELEASED))
        assertFalse(BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(BluetoothAudioRoutePolicy.Release.STUCK))
        assertFalse(BluetoothAudioRoutePolicy.shouldNotifyAudioRouteChanged(BluetoothAudioRoutePolicy.Release.NOT_NEEDED))
    }

    // ---------------------------------------------------- honest matching

    @Test
    fun commDeviceMatchesRoute_bothDirections() {
        assertTrue(BluetoothAudioRoutePolicy.commDeviceMatchesRoute(AudioRoute.BLUETOOTH, true))
        assertFalse(BluetoothAudioRoutePolicy.commDeviceMatchesRoute(AudioRoute.BLUETOOTH, false))
        for (route in allRoutes.filter { it != AudioRoute.BLUETOOTH }) {
            assertTrue("route=$route", BluetoothAudioRoutePolicy.commDeviceMatchesRoute(route, false))
            assertFalse("route=$route", BluetoothAudioRoutePolicy.commDeviceMatchesRoute(route, true))
        }
    }

    private fun confirmed(route: AudioRoute): SipAudioDevicePolicy.RouteClasses =
        SipAudioDevicePolicy.RouteClasses(route, playback = route, capture = route)

    @Test
    fun honestRouteClasses_unavailableWhenCommDeviceContradictsRequest() {
        // Bluetooth requested but Android is not on Bluetooth: never claim it.
        val bt = confirmed(AudioRoute.BLUETOOTH)
        val btHonest = BluetoothAudioRoutePolicy.honestRouteClasses(bt, appliedIsBluetooth = true, commDeviceIsBluetooth = false)
        assertEquals(AudioRoute.BLUETOOTH, btHonest.requested)
        assertEquals(null, btHonest.playback)
        assertEquals(null, btHonest.capture)
        assertEquals(bt, BluetoothAudioRoutePolicy.honestRouteClasses(bt, appliedIsBluetooth = true, commDeviceIsBluetooth = true))

        // #576 case kept: speaker requested while Android is still on Bluetooth.
        val speaker = confirmed(AudioRoute.SPEAKER)
        val stuck = BluetoothAudioRoutePolicy.honestRouteClasses(speaker, appliedIsBluetooth = false, commDeviceIsBluetooth = true)
        assertEquals(AudioRoute.SPEAKER, stuck.requested)
        assertEquals(null, stuck.playback)
        assertEquals(null, stuck.capture)
        assertEquals(speaker, BluetoothAudioRoutePolicy.honestRouteClasses(speaker, appliedIsBluetooth = false, commDeviceIsBluetooth = false))

        // Earpiece and wired behave like any non-Bluetooth request.
        val earpiece = confirmed(AudioRoute.EARPIECE)
        assertEquals(null, BluetoothAudioRoutePolicy.honestRouteClasses(earpiece, appliedIsBluetooth = false, commDeviceIsBluetooth = true).playback)
        assertEquals(earpiece, BluetoothAudioRoutePolicy.honestRouteClasses(earpiece, appliedIsBluetooth = false, commDeviceIsBluetooth = false))

        // A Bluetooth fallback applied while the request was something else:
        // the APPLIED class decides honesty, the request stays in the shape.
        val fallback = SipAudioDevicePolicy.RouteClasses(AudioRoute.SPEAKER, playback = AudioRoute.BLUETOOTH, capture = AudioRoute.BLUETOOTH)
        val fallbackHonest = BluetoothAudioRoutePolicy.honestRouteClasses(fallback, appliedIsBluetooth = true, commDeviceIsBluetooth = false)
        assertEquals(AudioRoute.SPEAKER, fallbackHonest.requested)
        assertEquals(null, fallbackHonest.playback)

        // A Bluetooth return whose re-assert was refused is never confirmed,
        // even while the comm device still reads Bluetooth from the stale link.
        assertEquals(
            null,
            BluetoothAudioRoutePolicy.honestRouteClasses(bt, appliedIsBluetooth = true, commDeviceIsBluetooth = true, linkUnproven = true).playback
        )
        assertEquals(
            bt,
            BluetoothAudioRoutePolicy.honestRouteClasses(bt, appliedIsBluetooth = true, commDeviceIsBluetooth = true, linkUnproven = false)
        )
    }

    // ------------------------------------------------- #831 fallback retry

    @Test
    fun shouldReloadForMissingOutput_anyRoute() {
        // #831: reload+reselect on missing playback for ANY route (was
        // Bluetooth-only; a null EARPIECE selection from SPEAKER fell
        // back to the Bluetooth default output and stuck there).
        assertTrue(BluetoothAudioRoutePolicy.shouldReloadForMissingOutput(outputPresent = false))
        assertFalse(BluetoothAudioRoutePolicy.shouldReloadForMissingOutput(outputPresent = true))
    }

    @Test
    fun shouldRetryRequestedRouteAfterFallback_nonBtRequestsOnly() {
        // #831 S20 Speaker->Phone: EARPIECE request fell back to the
        // Bluetooth default output; one requested-route retry must arm.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.EARPIECE, AudioRoute.BLUETOOTH, mayRetry = true, keyActive = true
            )
        )
        assertTrue(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.SPEAKER, AudioRoute.EARPIECE, mayRetry = true, keyActive = true
            )
        )
        // Fallback landed back on the requested route: nothing to retry.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.EARPIECE, AudioRoute.EARPIECE, mayRetry = true, keyActive = true
            )
        )
        // Bluetooth requests keep the BluetoothRetryPolicy path.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.BLUETOOTH, AudioRoute.EARPIECE, mayRetry = true, keyActive = true
            )
        )
        // Single-shot bound + call eligibility.
        assertFalse(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.EARPIECE, AudioRoute.BLUETOOTH, mayRetry = false, keyActive = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldRetryRequestedRouteAfterFallback(
                AudioRoute.EARPIECE, AudioRoute.BLUETOOTH, mayRetry = true, keyActive = false
            )
        )
    }

    @Test
    fun shouldArmRouteRetryOnCommMismatch_table() {
        // #831: post-apply comm mismatch re-drive, bounded to first applies.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldArmRouteRetryOnCommMismatch(
                mayRetry = true, appliedIsBluetooth = false, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldArmRouteRetryOnCommMismatch(
                mayRetry = false, appliedIsBluetooth = false, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldArmRouteRetryOnCommMismatch(
                mayRetry = true, appliedIsBluetooth = true, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldArmRouteRetryOnCommMismatch(
                mayRetry = true, appliedIsBluetooth = false, commDeviceIsBluetooth = false
            )
        )
    }

    @Test
    fun playerCheck_afterEverySwitchOfARunningCall() {
        fun check(from: AudioDeviceKind?, to: AudioDeviceKind, running: Boolean = true, pending: Boolean = false) =
            BluetoothAudioRoutePolicy.shouldCheckPlayerAfterSwitch(from, to, running, pending)

        assertTrue(check(AudioDeviceKind.SPEAKER, AudioDeviceKind.BLUETOOTH))
        assertTrue(check(AudioDeviceKind.EARPIECE, AudioDeviceKind.BLUETOOTH))
        assertTrue(check(AudioDeviceKind.BLUETOOTH, AudioDeviceKind.EARPIECE))
        assertTrue(check(AudioDeviceKind.BLUETOOTH, AudioDeviceKind.SPEAKER))
        assertFalse(check(AudioDeviceKind.EARPIECE, AudioDeviceKind.EARPIECE))
        assertTrue(check(AudioDeviceKind.EARPIECE, AudioDeviceKind.EARPIECE, pending = true))
        assertFalse(check(null, AudioDeviceKind.BLUETOOTH))
        assertFalse(check(AudioDeviceKind.SPEAKER, AudioDeviceKind.BLUETOOTH, running = false, pending = true))
    }

    @Test
    fun phoneCommDevice_onlyAfterAFailedClearAndNeverForBluetooth() {
        val select = BluetoothAudioRoutePolicy::shouldSelectPhoneCommDevice
        assertTrue(select(AudioRoute.EARPIECE, true))
        assertTrue(select(AudioRoute.SPEAKER, true))
        assertTrue(select(AudioRoute.WIRED_HEADSET, true))
        assertFalse(select(AudioRoute.EARPIECE, false))
        assertFalse(select(AudioRoute.BLUETOOTH, true))
    }

    @Test
    fun bluetoothLinkWait_onlyForAnAcceptedUnconfirmedRequestInARunningCall() {
        val wait = BluetoothAudioRoutePolicy::shouldWaitForBluetoothLink
        assertTrue(wait(true, true, false))
        assertFalse(wait(true, true, true))
        assertFalse(wait(false, true, false))
        assertFalse(wait(true, false, false))
    }

    @Test
    fun recoveryMarkedLeftBluetoothReassertsOnTheNextRequest() {
        // #1477 TWOFAULTS fault 2: the refused-link recovery marks the call off
        // Bluetooth (LEFT_BLUETOOTH) even when the release read NOT_NEEDED, so a
        // later "Try headset" re-asserts SCO instead of trusting the old cycle.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(
                AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldReassertCommunicationDevice(
                AudioRoute.BLUETOOTH, BluetoothAudioRoutePolicy.Cycle.ON_BLUETOOTH
            )
        )
        assertEquals(
            BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH,
            BluetoothAudioRoutePolicy.settledCycle(
                BluetoothAudioRoutePolicy.Cycle.LEFT_BLUETOOTH, appliedIsBluetooth = false, reassertAccepted = false
            )
        )
    }
}
