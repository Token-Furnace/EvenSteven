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

    /** Result of a bounded wait for Android to confirm a Bluetooth link. */
    enum class LinkWaitOutcome {
        /** The link is confirmed, or another call needs the route now. */
        APPLY_NOW,
        /** First timeout without confirmation: wait once more before applying. */
        RECHECK_ONCE,
        /** The recheck also expired: end the wait and apply regardless. */
        APPLY_AFTER_RECHECK
    }

    /**
     * Pure decision for link-wait completion. The initial wait plus one recheck
     * is bounded to [BLUETOOTH_LINK_TIMEOUT_MS] + [BLUETOOTH_LINK_RECHECK_MS].
     */
    fun linkWaitOutcome(
        end: BluetoothLinkWait.End,
        linkConfirmed: Boolean,
        rechecksUsed: Int
    ): LinkWaitOutcome = when {
        end == BluetoothLinkWait.End.LINK_UP || end == BluetoothLinkWait.End.OTHER_CALL ->
            LinkWaitOutcome.APPLY_NOW
        linkConfirmed -> LinkWaitOutcome.APPLY_NOW
        rechecksUsed < 1 -> LinkWaitOutcome.RECHECK_ONCE
        else -> LinkWaitOutcome.APPLY_AFTER_RECHECK
    }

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

    /**
     * #831: whether leaving Bluetooth must select the new device explicitly:
     * only after a plain clear did not take.
     */
    fun shouldSelectPhoneCommDevice(route: AudioRoute, clearFailedBefore: Boolean): Boolean =
        clearFailedBefore && route != AudioRoute.BLUETOOTH

    /**
     * #831: how long the headset link stays up after the player was told to
     * leave it. The SDK's old audio track is pinned to the headset and must be
     * gone before the link drops: on the S20 it otherwise keeps the shared
     * output on Bluetooth, and every new earpiece track is cut (about 36 times).
     */
    const val PLAYER_MOVE_WAIT_MS = 150L

    /** #831: longest wait for Android to confirm the headset link before the player opens anyway. */
    const val BLUETOOTH_LINK_TIMEOUT_MS = 1_000L

    /** #831: the single recheck re-arms the same link-timeout timer, so its window is [BLUETOOTH_LINK_TIMEOUT_MS]. */
    const val BLUETOOTH_LINK_RECHECK_MS = BLUETOOTH_LINK_TIMEOUT_MS

    /**
     * #831: whether a switch to Bluetooth must wait for the link: the headset
     * was requested in a running call and Android has not confirmed it yet.
     */
    fun shouldWaitForBluetoothLink(
        requestAccepted: Boolean,
        streamsRunning: Boolean,
        commDeviceIsBluetooth: Boolean
    ): Boolean = requestAccepted && streamsRunning && !commDeviceIsBluetooth

    /**
     * #831: wait before the player rebuild. S20 log: after a restart storm the
     * last blocked audio track was freed 1.25 s after Bluetooth was confirmed;
     * opening a stream before that fails again.
     */
    const val PLAYER_REBUILD_DELAY_MS = 1_500L

    /** #831: extra waits while the communication device is not Bluetooth yet. */
    const val PLAYER_REBUILD_MAX_WAITS = 2

    /** #831: how long the SDK's route changes stay off, so its deferred restart runs inside. */
    const val PLAYER_REBUILD_WINDOW_MS = 1_000L

    /**
     * #831: whether a route apply must check that the SDK's player still runs:
     * a running call moved from a known output to another one. Repeated applies
     * of one route need no new check, unless they cancelled a pending one.
     */
    fun shouldCheckPlayerAfterSwitch(
        previousOutput: AudioDeviceKind?,
        appliedOutput: AudioDeviceKind,
        streamsRunning: Boolean,
        checkWasPending: Boolean
    ): Boolean = streamsRunning &&
        (checkWasPending || (previousOutput != null && previousOutput != appliedOutput))

    // #831 outgoing earpiece leak: with a headset wanted, the SDK can open
    // the call's voice path on the handset for a few hundred ms while the
    // Bluetooth audio link is still coming up (device proof S20 be5a48ecd:
    // 7/10 outgoing calls, far-end packets already arriving). The engine
    // silences far-end PLAYBACK only (gain -80 dB; mic/mute untouched)
    // from INVITE until the headset profile reports audio CONNECTED
    // (BluetoothHeadset.isAudioConnected — NOT the app's comm-device
    // "matched" line, which device proof showed firing before the link
    // was up), bounded by PLAYBACK_HOLD_LIMIT_MS, after which playback
    // resumes wherever the call is. A route tap, an unmute, call end, or
    // a lost headset ends the hold at once (engine wiring).
    /**
     * How long outgoing playback may stay silenced awaiting the headset
     * link. Raised from 1250 ms: S25 measured the output moving to
     * Bluetooth up to 357 ms AFTER profile-connected (7/30 calls), and
     * the longest connected time on the old release was ~1008 ms, so
     * 1250 could expire before the route really moved. 1600 ms covers
     * worst-connected + worst-lag + one poll tick with headroom; the
     * AND-condition (connected + routed) releases far earlier in the
     * common case where the output moves first (23/30 calls).
     */
    const val PLAYBACK_HOLD_LIMIT_MS: Long = 1600L

    /** Playback-hold release poll cadence. */
    const val PLAYBACK_HOLD_POLL_MS: Long = 100L

    /**
     * How long the routed-to-Bluetooth state must hold before release.
     * S25 on 2216aaf7c6: in 2/30 calls the hold ended 114/127 ms before
     * Android actually closed the earpiece (silent by luck) — the SDK
     * output selection flipped before the framework stream really
     * moved. 200 ms of sustained routed state covers both observed
     * gaps; the S25 retest measures whether it suffices.
     */
    const val PLAYBACK_HOLD_SETTLE_MS: Long = 200L

    /** Headset wanted for the outgoing playback hold: permission granted and an SCO/BLE device available to assert. */
    fun bluetoothWantedForHold(permissionGranted: Boolean, scoDeviceAvailable: Boolean): Boolean =
        permissionGranted && scoDeviceAvailable

    /** Arm the outgoing call-start playback hold only when a headset is wanted, its audio link is not yet connected, and the call is not an emergency call. (Incoming measured clean on clean bases: S20 0/10, S25 0/30 — no incoming arm.) */
    fun shouldHoldPlaybackAtCallStart(
        bluetoothWanted: Boolean,
        headsetAudioConnected: Boolean,
        emergencyCall: Boolean
    ): Boolean = bluetoothWanted && !headsetAudioConnected && !emergencyCall

    /**
     * Whether the hold may release early: the headset profile reports
     * audio CONNECTED *and* the SDK output is really routed to Bluetooth.
     * Device proof (S25, c7f3fb952b): profile-connected alone released
     * 122 ms before the output actually moved to Bluetooth, leaking
     * ~50 ms of far-end sound on the earpiece (1/30 outgoing calls).
     * Release additionally requires Android's comm device on Bluetooth,
     * sustained routed for PLAYBACK_HOLD_SETTLE_MS (S25 on 2216aaf7c6:
     * hold ended 114/127 ms before Android closed the earpiece in 2/30).
     */
    fun shouldReleasePlaybackHold(
        headsetAudioConnected: Boolean,
        outputIsBluetooth: Boolean,
        commDeviceIsBleHeadset: Boolean = false,
        commDeviceIsBluetooth: Boolean = false,
        routedForMs: Long = PLAYBACK_HOLD_SETTLE_MS
    ): Boolean = outputIsBluetooth && commDeviceIsBluetooth &&
        (headsetAudioConnected || commDeviceIsBleHeadset) &&
        routedForMs >= PLAYBACK_HOLD_SETTLE_MS

    /** Whether the hold has reached its limit and playback resumes wherever the call is. */
    fun playbackHoldExpired(elapsedMs: Long): Boolean = elapsedMs >= PLAYBACK_HOLD_LIMIT_MS

    /**
     * Whether the pre-INVITE dial assert should run: permission granted,
     * comm device not already Bluetooth, and an SCO/BLE comm device
     * available to assert. Starting the link before the INVITE shortens
     * the silenced window but cannot replace the hold. Pure decision;
     * the engine performs the platform calls behind it.
     */
    fun shouldAssertBluetoothCommDeviceForDial(
        permissionGranted: Boolean,
        commDeviceIsBluetooth: Boolean,
        scoDeviceAvailable: Boolean
    ): Boolean = permissionGranted && !commDeviceIsBluetooth && scoDeviceAvailable
}
