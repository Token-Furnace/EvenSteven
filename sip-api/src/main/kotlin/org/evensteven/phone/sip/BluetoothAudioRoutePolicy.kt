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
     * Whether to re-assert the communication device before applying [applied].
     * Only a Bluetooth request that follows a previous Bluetooth leave needs
     * it; first-time Bluetooth (call starts on it, or a headset connects
     * mid-call) is left to Telecom, which establishes SCO itself and works.
     */
    fun shouldReassertCommunicationDevice(applied: AudioRoute, cycle: Cycle): Boolean =
        applied == AudioRoute.BLUETOOTH && cycle == Cycle.LEFT_BLUETOOTH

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
}
