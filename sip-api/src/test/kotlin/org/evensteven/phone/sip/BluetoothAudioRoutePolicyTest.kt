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
    fun shouldSuppressReleaseClear_windowEdges() {
        // #831 switch storm: no recorded attempt always allows the clear.
        assertFalse(BluetoothAudioRoutePolicy.shouldSuppressReleaseClear(null, nowMs = 10_000))
        // Inside the window (previous clear still settling): suppress.
        assertTrue(BluetoothAudioRoutePolicy.shouldSuppressReleaseClear(10_000, nowMs = 10_000))
        assertTrue(
            BluetoothAudioRoutePolicy.shouldSuppressReleaseClear(
                10_000, nowMs = 10_000 + BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS - 1
            )
        )
        // At/after the window: allow again (bounded retry, never wedged).
        assertFalse(
            BluetoothAudioRoutePolicy.shouldSuppressReleaseClear(
                10_000, nowMs = 10_000 + BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldSuppressReleaseClear(
                10_000, nowMs = 10_000 + BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS + 5_000
            )
        )
        // The backoff window is the BT device-refresh cadence.
        assertEquals(
            BluetoothRetryPolicy.REFRESH_INTERVAL_MS,
            BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS
        )
    }

    @Test
    fun releaseClearBudgetExhausted_afterInitialPlusTwoRetries() {
        // #831 acceptance 1.2: initial clear + at most 2 retries per
        // leave episode; the budget then stays spent until reset
        // (comm device observed non-Bluetooth, Bluetooth re-apply, or
        // call end — engine-side rearm pins live in the wiring test).
        assertFalse(BluetoothAudioRoutePolicy.releaseClearBudgetExhausted(0))
        assertFalse(BluetoothAudioRoutePolicy.releaseClearBudgetExhausted(1))
        assertFalse(BluetoothAudioRoutePolicy.releaseClearBudgetExhausted(2))
        assertTrue(BluetoothAudioRoutePolicy.releaseClearBudgetExhausted(3))
        assertTrue(BluetoothAudioRoutePolicy.releaseClearBudgetExhausted(4))
        assertEquals(3, BluetoothAudioRoutePolicy.MAX_RELEASE_CLEAR_ATTEMPTS_PER_EPISODE)
    }

    @Test
    fun shouldScheduleReleaseRetry_onlyWindowSuppressedWithinBudget() {
        // #831 acceptance 1.2: the retry is timer-triggered, but only a
        // window suppression (still settling) arms one — never when the
        // episode budget is already spent, never twice for one call.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldScheduleReleaseRetry(
                triggered = true, budgetExhausted = false, retryAlreadyScheduled = false
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldScheduleReleaseRetry(
                triggered = true, budgetExhausted = true, retryAlreadyScheduled = false
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldScheduleReleaseRetry(
                triggered = true, budgetExhausted = false, retryAlreadyScheduled = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldScheduleReleaseRetry(
                triggered = false, budgetExhausted = false, retryAlreadyScheduled = false
            )
        )
    }

    @Test
    fun shouldAssertBluetoothCommDeviceForDial_table() {
        // #831 defect 3: assert at dial only with permission, comm not
        // already Bluetooth, and an SCO/BLE comm device available.
        assertTrue(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = false, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = false, commDeviceIsBluetooth = false, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = true, scoDeviceAvailable = true
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.shouldAssertBluetoothCommDeviceForDial(
                permissionGranted = true, commDeviceIsBluetooth = false, scoDeviceAvailable = false
            )
        )
    }

    @Test
    fun decideReleaseClear_neverFollows_exhaustsBudgetAndStaysSuppressed() {
        // Fake-device timeline, Android never leaves Bluetooth: every
        // real clear comes back STUCK (attempt recorded), repeats inside
        // the window suppress, retries after the window spend the next
        // attempts, and the episode ends budget-spent — no storm.
        val w = BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS
        var attempts = 0
        var last: Long? = null
        fun act(now: Long) = BluetoothAudioRoutePolicy.decideReleaseClear(attempts, last, now)
        fun cleared(now: Long) { attempts++; last = now }
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.CLEAR, act(0L))
        cleared(0L)
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_WINDOW, act(800L))
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.CLEAR, act(w))
        cleared(w)
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_WINDOW, act(w + 800))
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.CLEAR, act(2 * w))
        cleared(2 * w)
        // Budget spent (initial + 2 retries): suppressed forever after,
        // however much time passes — until an episode reset (engine-side).
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_BUDGET, act(3 * w))
        assertEquals(BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_BUDGET, act(60_000L))
    }

    @Test
    fun decideReleaseClear_followsLate_clearsOnRetry() {
        // Fake-device timeline: first clear STUCK, device follows during
        // the window — the timer retry at the window edge clears for real
        // (attempt 2), and a released outcome resets episode state in the
        // engine (attempts/last cleared there, pinned by wiring tests).
        val w = BluetoothAudioRoutePolicy.RELEASE_CLEAR_BACKOFF_MS
        assertEquals(
            BluetoothAudioRoutePolicy.ReleaseClearAction.CLEAR,
            BluetoothAudioRoutePolicy.decideReleaseClear(0, null, 0L)
        )
        assertEquals(
            BluetoothAudioRoutePolicy.ReleaseClearAction.CLEAR,
            BluetoothAudioRoutePolicy.decideReleaseClear(1, 0L, w)
        )
        // Immediate repeat after the retry attempt is window-suppressed.
        assertEquals(
            BluetoothAudioRoutePolicy.ReleaseClearAction.SUPPRESS_WINDOW,
            BluetoothAudioRoutePolicy.decideReleaseClear(2, w, w + 100)
        )
    }

    @Test
    fun preselectAction_answerBeforeLinkUp_sequence() {
        // #831 defect 3, driven as a fake-device sequence: answer arrives
        // before the Bluetooth link is up (nothing listed, SCO available
        // to assert) -> ASSERT_THEN_RESELECT; once listed -> APPLY.
        assertEquals(
            BluetoothAudioRoutePolicy.PreselectAction.ASSERT_THEN_RESELECT,
            BluetoothAudioRoutePolicy.preselectAction(
                permissionGranted = true, bluetoothOutputListed = false, scoDeviceAvailable = true
            )
        )
        assertEquals(
            BluetoothAudioRoutePolicy.PreselectAction.APPLY,
            BluetoothAudioRoutePolicy.preselectAction(
                permissionGranted = true, bluetoothOutputListed = true, scoDeviceAvailable = true
            )
        )
        assertEquals(
            BluetoothAudioRoutePolicy.PreselectAction.SKIP,
            BluetoothAudioRoutePolicy.preselectAction(
                permissionGranted = true, bluetoothOutputListed = false, scoDeviceAvailable = false
            )
        )
        assertEquals(
            BluetoothAudioRoutePolicy.PreselectAction.SKIP,
            BluetoothAudioRoutePolicy.preselectAction(
                permissionGranted = false, bluetoothOutputListed = true, scoDeviceAvailable = true
            )
        )
        assertEquals(
            BluetoothAudioRoutePolicy.PreselectAction.APPLY,
            BluetoothAudioRoutePolicy.preselectAction(
                permissionGranted = true, bluetoothOutputListed = true, scoDeviceAvailable = false
            )
        )
    }

    @Test
    fun shouldHoldAudioForBluetooth_onlyWhenWantedAndNotApplied() {
        // #831 defect 3: gate only a wanted-but-not-ready Bluetooth
        // route; no-BT calls (not wanted) sound at once as today.
        assertTrue(BluetoothAudioRoutePolicy.shouldHoldAudioForBluetooth(true, false))
        assertFalse(BluetoothAudioRoutePolicy.shouldHoldAudioForBluetooth(true, true))
        assertFalse(BluetoothAudioRoutePolicy.shouldHoldAudioForBluetooth(false, false))
        assertFalse(BluetoothAudioRoutePolicy.shouldHoldAudioForBluetooth(false, true))
    }

    @Test
    fun isBluetoothAudioReady_requiresScoConnectedPastMargin() {
        // #831 defect 3 (s20-coord device proof, build 605e64af): the
        // comm device and SDK stream events report Bluetooth up to
        // ~2 s before SCO connects; releasing on them played far-side
        // sound on the still-open earpiece (3/3 instant-answer calls).
        // Ready needs SCO connected itself, sustained past the margin
        // covering the 205-288 ms earpiece-close lag after connect.
        val m = BluetoothAudioRoutePolicy.AUDIO_RELEASE_MARGIN_MS
        // Bluetooth stream event + comm reading Bluetooth, but SCO not
        // connected: still held, however long it has been.
        assertFalse(
            BluetoothAudioRoutePolicy.isBluetoothAudioReady(
                cycleOnBluetooth = true, commDeviceIsBluetooth = true,
                scoConnected = false, scoConnectedForMs = 10_000
            )
        )
        // SCO just connected: margin not yet served.
        assertFalse(
            BluetoothAudioRoutePolicy.isBluetoothAudioReady(
                cycleOnBluetooth = true, commDeviceIsBluetooth = true,
                scoConnected = true, scoConnectedForMs = m - 1
            )
        )
        // SCO connected past the margin, cycle latched, comm BT: ready.
        assertTrue(
            BluetoothAudioRoutePolicy.isBluetoothAudioReady(
                cycleOnBluetooth = true, commDeviceIsBluetooth = true,
                scoConnected = true, scoConnectedForMs = m
            )
        )
        // Any missing conjunct: not ready.
        assertFalse(
            BluetoothAudioRoutePolicy.isBluetoothAudioReady(
                cycleOnBluetooth = false, commDeviceIsBluetooth = true,
                scoConnected = true, scoConnectedForMs = m + 1
            )
        )
        assertFalse(
            BluetoothAudioRoutePolicy.isBluetoothAudioReady(
                cycleOnBluetooth = true, commDeviceIsBluetooth = false,
                scoConnected = true, scoConnectedForMs = m + 1
            )
        )
    }

    @Test
    fun bluetoothWantedForHold_needsPermissionAndDevice() {
        // #831 defect 3: wanted is sampled BEFORE preselect; it is
        // permission + listed device only. The comm-device state must
        // not satisfy it (preselect can flip comm to Bluetooth before
        // SCO connects, which previously skipped the hold entirely).
        assertTrue(BluetoothAudioRoutePolicy.bluetoothWantedForHold(true, true))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(false, true))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(true, false))
        assertFalse(BluetoothAudioRoutePolicy.bluetoothWantedForHold(false, false))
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
}
