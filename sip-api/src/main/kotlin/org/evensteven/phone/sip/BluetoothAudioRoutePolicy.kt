package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * Pure lifecycle policy for Android's Bluetooth communication device across
 * mid-call route switches (#831 D1).
 *
 * Android 12+ (API 31) replaced the legacy SCO calls with
 * `AudioManager.setCommunicationDevice` / `clearCommunicationDevice`. The
 * Linphone SDK still drives the legacy `startBluetoothSco()` /
 * `stopBluetoothSco()` pair, which the platform ignores while a call owns the
 * SCO link. Consequences this policy encodes:
 *
 *  - leaving Bluetooth must actually clear the communication device (the old
 *    reflective `setCommunicationDevice(null)` is rejected: the parameter is
 *    `@NonNull` on API 31+);
 *  - returning to Bluetooth after having left it must re-assert the SCO
 *    communication device, otherwise player/capture reopen on a dead SCO link
 *    (digital silence both ways) while every layer logs the route as matched;
 *  - a Bluetooth apply that finds Android's communication device not (yet)
 *    Bluetooth must also re-assert it (#831 D4 call-start race): Telecom can
 *    report BLUETOOTH before SCO is up, and the framework can then move the
 *    player stream to another device without any route change;
 *  - "matched" is only honest while Android's communication device agrees
 *    with the requested route.
 *
 * Kept free of Android/SDK types so plain JVM tests drive the whole matrix.
 */
object BluetoothAudioRoutePolicy {

    /**
     * Where a call sits in the Bluetooth leave/return cycle. Tracked per call
     * key by the engine; the cycle only advances on an applied route.
     */
    enum class Cycle {
        /** Bluetooth was never applied on this call. */
        NEVER,

        /** Bluetooth is the last applied route. */
        ON_BLUETOOTH,

        /** A non-Bluetooth route was applied after Bluetooth: SCO may be half torn down. */
        LEFT_BLUETOOTH
    }

    /**
     * How a non-Bluetooth release of Android's communication device ended,
     * decided by the platform read AFTER the attempt (the API return value is
     * not trusted: `clearCommunicationDevice()` is void and can silently
     * no-op, and legacy SCO calls report nothing useful).
     */
    enum class Release {
        /** The request was not a non-Bluetooth route with a live Bluetooth comm device. */
        NOT_NEEDED,

        /** Android's communication device is no longer Bluetooth. */
        RELEASED,

        /** The release was attempted but Android still reports a Bluetooth communication device. */
        STUCK;

        /** Whether a release was actually requested for this route. */
        val attempted: Boolean get() = this != NOT_NEEDED
    }

    /**
     * Advances the cycle for an applied [route]. Bluetooth always re-enters
     * [Cycle.ON_BLUETOOTH]; leaving it is recorded for any later non-Bluetooth
     * apply, because the SCO teardown already happened by the time the next
     * Bluetooth request arrives.
     */
    fun nextCycle(current: Cycle, applied: AudioRoute): Cycle =
        nextCycle(current, appliedIsBluetooth = applied == AudioRoute.BLUETOOTH)

    /** Boolean form for call sites that know the applied device class, not an [AudioRoute]. */
    fun nextCycle(current: Cycle, appliedIsBluetooth: Boolean): Cycle = when {
        appliedIsBluetooth -> Cycle.ON_BLUETOOTH
        current == Cycle.ON_BLUETOOTH -> Cycle.LEFT_BLUETOOTH
        else -> current
    }

    /**
     * Cycle after an apply that may have re-asserted the communication
     * device. A Bluetooth return whose re-assert was not accepted stays
     * [Cycle.LEFT_BLUETOOTH], so the next request retries instead of
     * pretending the SCO link was rebuilt.
     */
    fun settledCycle(current: Cycle, appliedIsBluetooth: Boolean, reassertAccepted: Boolean): Cycle {
        if (appliedIsBluetooth && current == Cycle.LEFT_BLUETOOTH && !reassertAccepted) {
            return Cycle.LEFT_BLUETOOTH
        }
        return nextCycle(current, appliedIsBluetooth)
    }

    /**
     * Whether to re-assert the communication device before applying [applied]
     * on the leave/return cycle alone. Only a Bluetooth request that follows
     * a previous Bluetooth leave needs it under this rule; first-time
     * Bluetooth is normally left to Telecom, which establishes SCO itself.
     * The #831 D4 observation rule below covers the call-start race where
     * Telecom reported Bluetooth but the communication device is not there.
     */
    fun shouldReassertCommunicationDevice(applied: AudioRoute, cycle: Cycle): Boolean =
        applied == AudioRoute.BLUETOOTH && cycle == Cycle.LEFT_BLUETOOTH

    /**
     * #831 D4 call-start race: whether a Bluetooth apply must re-assert the
     * communication device because Android's current communication device is
     * not Bluetooth. Cycle-independent by construction: the decision is made
     * from the live platform observation fed in by the engine, so it covers
     * the initial Telecom-echo apply (`NEVER`), repeated echoes
     * (`ON_BLUETOOTH` while SCO dropped), and a return after leaving
     * (`LEFT_BLUETOOTH`, where the D1 cycle rule already fires). Once the
     * communication device reads Bluetooth this is false, so a successful
     * re-assert cannot retrigger itself; a non-Bluetooth route never
     * re-asserts (the release path owns a stale Bluetooth comm device).
     */
    fun shouldReassertCommunicationDeviceWhenCommNotBluetooth(
        appliedIsBluetooth: Boolean,
        commDeviceIsBluetooth: Boolean
    ): Boolean = appliedIsBluetooth && !commDeviceIsBluetooth

    /** [AudioRoute] form of [shouldReassertCommunicationDeviceWhenCommNotBluetooth]. */
    fun shouldReassertCommunicationDeviceWhenCommNotBluetooth(
        applied: AudioRoute,
        commDeviceIsBluetooth: Boolean
    ): Boolean = shouldReassertCommunicationDeviceWhenCommNotBluetooth(
        appliedIsBluetooth = applied == AudioRoute.BLUETOOTH,
        commDeviceIsBluetooth = commDeviceIsBluetooth
    )

    /**
     * Release verdict from the pre/post platform observations. A Bluetooth
     * request never releases; a non-Bluetooth request only when the comm
     * device was Bluetooth. If it is still Bluetooth afterwards the release
     * is [Release.STUCK] and must be reported honestly.
     */
    fun releaseOutcome(
        requested: AudioRoute,
        commDeviceWasBluetooth: Boolean,
        commDeviceStillBluetooth: Boolean
    ): Release = when {
        requested == AudioRoute.BLUETOOTH || !commDeviceWasBluetooth -> Release.NOT_NEEDED
        commDeviceStillBluetooth -> Release.STUCK
        else -> Release.RELEASED
    }

    /** #576 preserved: only an actual release may be announced to the SDK. */
    fun shouldNotifyAudioRouteChanged(release: Release): Boolean = release == Release.RELEASED

    /**
     * Minimum spacing between two `clearCommunicationDevice` attempts for
     * the same call while a leave-release is still settling (#831 switch
     * storm). Android's comm-device switch after a clear takes on the
     * order of a second (SCO teardown); clearing again inside that window
     * restarts the platform switch, the player stream disconnects, and
     * the SDK reopen loop keeps the switch from ever completing. The
     * window reuses the BT device-refresh cadence (1500 ms).
     */
    const val RELEASE_CLEAR_BACKOFF_MS: Long = BluetoothRetryPolicy.REFRESH_INTERVAL_MS

    /**
     * Whether a repeat release-clear must be suppressed because the
     * previous clear for this call is still settling. Fail-open: no
     * recorded attempt, or a window that already elapsed, always allows
     * the clear — a genuinely stuck comm device is retried on the next
     * dispatch after the window, never wedged.
     */
    fun shouldSuppressReleaseClear(lastAttemptAtMs: Long?, nowMs: Long): Boolean =
        lastAttemptAtMs != null && nowMs - lastAttemptAtMs < RELEASE_CLEAR_BACKOFF_MS

    /**
     * Maximum real `clearCommunicationDevice` attempts per leave episode
     * (#831 acceptance 1.2: initial clear + at most 2 retries). Once the
     * budget is spent the engine stops clearing for this episode and
     * keeps publishing the honest unavailable/actual route instead of
     * restarting Android's switch on every echo; the budget resets when
     * the comm device is observed non-Bluetooth, on Bluetooth apply, or
     * at call end — a later genuine leave gets a fresh budget.
     */
    const val MAX_RELEASE_CLEAR_ATTEMPTS_PER_EPISODE: Int = 3

    /** Whether this leave episode already spent its clear budget. */
    fun releaseClearBudgetExhausted(attemptsInEpisode: Int): Boolean =
        attemptsInEpisode >= MAX_RELEASE_CLEAR_ATTEMPTS_PER_EPISODE

    /**
     * #831 acceptance 1.2: whether a suppressed release-clear should arm
     * its own timer retry. Only a window suppression arms a retry (the
     * budget-exhausted case is terminal for the episode), and never two
     * timers for the same call — the retry is engine-triggered, not
     * left to chance echoes.
     */
    fun shouldScheduleReleaseRetry(
        triggered: Boolean,
        budgetExhausted: Boolean,
        retryAlreadyScheduled: Boolean
    ): Boolean = triggered && !budgetExhausted && !retryAlreadyScheduled

    /** What the engine should do with a non-Bluetooth release request. */
    enum class ReleaseClearAction {
        /** Issue the clear now (spends one episode attempt). */
        CLEAR,

        /** Previous clear still settling: suppress, arm the timer retry. */
        SUPPRESS_WINDOW,

        /** Episode budget spent: suppress until the episode resets. */
        SUPPRESS_BUDGET
    }

    /**
     * Pure release-clear decision for one episode instant (#831): budget
     * exhaustion dominates, then the settling window. The engine feeds
     * its per-call attempt stamp/count and applies the result; behavior
     * tests drive this with a fake comm-device timeline (never follows,
     * follows late, follows after a retry) without Android.
     */
    fun decideReleaseClear(attemptsInEpisode: Int, lastAttemptAtMs: Long?, nowMs: Long): ReleaseClearAction =
        when {
            releaseClearBudgetExhausted(attemptsInEpisode) -> ReleaseClearAction.SUPPRESS_BUDGET
            shouldSuppressReleaseClear(lastAttemptAtMs, nowMs) -> ReleaseClearAction.SUPPRESS_WINDOW
            else -> ReleaseClearAction.CLEAR
        }

    /** What preselect should do first for a Bluetooth route request. */
    enum class PreselectAction {
        /** Bluetooth device already listed: apply it now. */
        APPLY,

        /** No Bluetooth device listed yet: assert SCO, then look again. */
        ASSERT_THEN_RESELECT,

        /** No permission or no SCO device to assert: leave the default path. */
        SKIP
    }

    /**
     * Pure preselect decision (#831 defect 3): with permission, a listed
     * Bluetooth device applies immediately; without one but with an
     * assertable SCO device, assert first (the listing lands once SCO
     * opens); otherwise skip and keep today's default path. Behavior
     * tests drive answer-before-link-up sequences through this table.
     */
    fun preselectAction(
        permissionGranted: Boolean,
        bluetoothOutputListed: Boolean,
        scoDeviceAvailable: Boolean
    ): PreselectAction = when {
        !permissionGranted -> PreselectAction.SKIP
        bluetoothOutputListed -> PreselectAction.APPLY
        scoDeviceAvailable -> PreselectAction.ASSERT_THEN_RESELECT
        else -> PreselectAction.SKIP
    }

    /**
     * #831 defect 3: whether call audio must be gated OFF in the initial
     * offer/answer until Bluetooth is ready. True only when Bluetooth
     * was wanted (an SCO device was assertable at dial/answer time) but
     * preselect could not apply it yet (not listed / link still coming
     * up) — otherwise the SDK opens the earpiece first and far-side
     * audio can play there. No Bluetooth device at all => never gated,
     * the call sounds at once exactly as today.
     */
    fun shouldHoldAudioForBluetooth(bluetoothWanted: Boolean, bluetoothReady: Boolean): Boolean =
        bluetoothWanted && !bluetoothReady

    /**
     * #831 defect 2: OPEN — the app-side volume restore was removed from
     * this PR after device proof (S20, build 605e64af): a snapshot taken
     * BETWEEN the SDK volume hack's ±1 up/down steps saves the
     * mid-flight level, and "restoring" it then writes a wrong level
     * (Bluetooth 3 -> 5, 1 of 6 BT calls) — worse than the +1 drift it
     * chased, and the SCO-stream write also overwrote a level the
     * Bluetooth stack had just set. Timing cannot repair a mid-steps
     * snapshot. The steps themselves are unconditional in the pinned
     * 5.4.129 lib (no disable switch exists in the AAR/native), so the
     * real fix is stopping them at source (SDK rebuild). Until then
     * the pre-existing ±1 drift stands and the app never writes stream
     * volumes on this path.
     */

    /**
     * #831 defect 3: whether Bluetooth is wanted for the audio hold:
     * permission granted and an SCO/BLE comm device available. Must be
     * sampled BEFORE preselect runs (s20-coord device proof): preselect
     * can flip the comm device to Bluetooth before SCO connects, and a
     * wanted-read after that (which treated comm-active as satisfied)
     * skipped the hold while the streams still opened on the earpiece.
     */
    fun bluetoothWantedForHold(permissionGranted: Boolean, scoDeviceAvailable: Boolean): Boolean =
        permissionGranted && scoDeviceAvailable

    /**
     * #831 defect 3: whether held local media may be released onto
     * Bluetooth. Ready means the headset profile's audio is actually
     * CONNECTED (BluetoothHeadset STATE_AUDIO_CONNECTED == framework
     * AUDIO_STATE 12; sampled by the engine via isAudioConnected) and
     * has been for at least AUDIO_RELEASE_MARGIN_MS, with the cycle
     * latched ON_BLUETOOTH and the comm device reading Bluetooth.
     * Device proof (S20): comm device, SDK stream events AND output
     * device listings all report Bluetooth while the headset state
     * machine is still CONNECTING, up to ~2s before audio connects
     * (earpiece closed 205-288ms after AUDIO_STATE 12 in 5/5 logs;
     * instant-answer calls released on the early signals played
     * far-side on the earpiece). A listed/streaming Bluetooth device
     * without audio CONNECTED must NOT release the hold. LE Audio
     * headsets have no such state: never ready here, so the hold
     * releases at the limit with the fallback published honestly.
     */
    fun isBluetoothAudioReady(
        cycleOnBluetooth: Boolean,
        commDeviceIsBluetooth: Boolean,
        scoConnected: Boolean,
        scoConnectedForMs: Long
    ): Boolean = cycleOnBluetooth && commDeviceIsBluetooth && scoConnected &&
        scoConnectedForMs >= AUDIO_RELEASE_MARGIN_MS

    /** Margin after SCO-connected before held audio releases (covers
     * the measured 205-288ms earpiece-close lag after SCO connect). */
    const val AUDIO_RELEASE_MARGIN_MS: Long = 400L

    /** #831 defect 3: how long audio may be gated awaiting Bluetooth. */
    const val AUDIO_GATE_LIMIT_MS: Long = 1500L

    /** #831 defect 3: audio-gate readiness poll cadence. */
    const val AUDIO_GATE_POLL_MS: Long = 100L

    /**
     * #831 defect 3: whether the pre-INVITE dial assert should run:
     * permission granted, comm device not already Bluetooth, and an
     * SCO/BLE comm device available to assert. Pure decision; the
     * engine performs the platform calls behind it.
     */
    fun shouldAssertBluetoothCommDeviceForDial(
        permissionGranted: Boolean,
        commDeviceIsBluetooth: Boolean,
        scoDeviceAvailable: Boolean
    ): Boolean = permissionGranted && !commDeviceIsBluetooth && scoDeviceAvailable

    /**
     * Honest confirmation: a Bluetooth request is matched only while Android's
     * communication device is Bluetooth, a non-Bluetooth request only while it
     * is not. This is the observable half of "no matched log unless the route
     * is actually live".
     */
    fun commDeviceMatchesRoute(requested: AudioRoute, commDeviceIsBluetooth: Boolean): Boolean =
        commDeviceMatchesRoute(requested == AudioRoute.BLUETOOTH, commDeviceIsBluetooth)

    /** Boolean form for an applied device class (e.g. a fallback that is not the request). */
    fun commDeviceMatchesRoute(appliedIsBluetooth: Boolean, commDeviceIsBluetooth: Boolean): Boolean =
        appliedIsBluetooth == commDeviceIsBluetooth

    /**
     * Honest published classes: when the communication device contradicts the
     * APPLIED device class, no side is confirmed - the same shape #576 used for
     * the stuck Bluetooth case, generalized to both directions. [classes]
     * keeps the requested route for the unavailable shape; [appliedIsBluetooth]
     * is what the engine actually selected (a fallback may differ from the
     * request). [linkUnproven] marks a Bluetooth return whose SCO re-assert was
     * not accepted: the communication device may still read Bluetooth from the
     * previous (stale) link, so nothing may be confirmed until a later attempt
     * succeeds. Otherwise [classes] pass through untouched.
     */
    fun honestRouteClasses(
        classes: SipAudioDevicePolicy.RouteClasses,
        appliedIsBluetooth: Boolean,
        commDeviceIsBluetooth: Boolean,
        linkUnproven: Boolean = false
    ): SipAudioDevicePolicy.RouteClasses =
        if (!linkUnproven && commDeviceMatchesRoute(appliedIsBluetooth, commDeviceIsBluetooth)) classes
        else SipAudioDevicePolicy.unavailableRouteClasses(classes.requested)

    /**
     * #831 (S20 repro: Speaker -> Phone lands on Bluetooth): whether a
     * missing playback selection should trigger one sound-device reload
     * + reselect. Any route (was Bluetooth-only at the engine call
     * site): the SDK device list can transiently lack the requested
     * playback device, and a null EARPIECE selection then falls back to
     * the core default output — on a headset-connected call that is the
     * Bluetooth device, which sticks behind an unavailable publish.
     * The refresh throttle stays at the call site.
     */
    fun shouldReloadForMissingOutput(outputPresent: Boolean): Boolean = !outputPresent

    /**
     * #831: whether a fallback apply that landed on a DIFFERENT route
     * than requested should schedule one delayed re-apply of the
     * REQUESTED route (the device list may have settled by then).
     * Non-Bluetooth requests only — a Bluetooth request's fallback
     * retry is owned by BluetoothRetryPolicy.shouldScheduleRetry.
     * Single-shot by construction: the retry runs mayRetry=false.
     */
    fun shouldRetryRequestedRouteAfterFallback(
        requested: AudioRoute,
        appliedFallback: AudioRoute,
        mayRetry: Boolean,
        keyActive: Boolean
    ): Boolean = mayRetry && keyActive &&
        requested != AudioRoute.BLUETOOTH && requested != appliedFallback

    /**
     * #831: whether a post-apply comm-device mismatch should arm one
     * delayed re-apply of the requested route: a non-Bluetooth route
     * was applied, but the comm device reads Bluetooth at publish time
     * (it flipped/stayed Bluetooth after the release check at apply
     * entry read NOT_NEEDED). Without the re-drive the mismatch is
     * published unavailable forever. Bounded by mayRetry, exactly like
     * the fallback retry.
     */
    fun shouldArmRouteRetryOnCommMismatch(
        mayRetry: Boolean,
        appliedIsBluetooth: Boolean,
        commDeviceIsBluetooth: Boolean
    ): Boolean = mayRetry && !appliedIsBluetooth && commDeviceIsBluetooth
}
