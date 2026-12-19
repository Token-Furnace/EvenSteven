package org.evensteven.phone.telecom

/**
 * Pure decision policy for the one-shot cellular audio assert-repair (#166/#177).
 *
 * Android-free: the manager derives [RouteClass] from the raw Telecom route int so
 * unspecified/unknown values stay distinguishable, and passes plain values in.
 *
 * The one-shot assert is consumed only when a repair is actually performed. A clean
 * callback that needs no repair leaves the assert available so a later transient
 * framework mute on the same call can still be repaired exactly once. At most one
 * repair sequence per call.
 *
 * Moved to :telecom-sim in #17 slice15.
 */
object CellularAudioAssertPolicy {

    /** Route class derived from the raw Telecom CallAudioState route int. */
    enum class RouteClass {
        EARPIECE,
        SPEAKER,
        WIRED_HEADSET,
        BLUETOOTH,
        /** Raw ROUTE_STREAMING (16): a real framework route, never reset to earpiece. */
        STREAMING,
        /** Raw ROUTE_WIRED_OR_EARPIECE (5): a real framework route, never reset to earpiece. */
        WIRED_OR_EARPIECE,
        /** Unspecified/unknown route value; the only class eligible for route repair. */
        UNKNOWN
    }

    /** Actions the manager should take for an ACTIVE-call audio callback. */
    data class Decision(
        val clearMute: Boolean,
        val resetRouteToEarpiece: Boolean,
        val consumeAssert: Boolean
    ) {
        val needsRepair: Boolean get() = clearMute || resetRouteToEarpiece
    }

    /**
     * Decide the assert-repair actions for a call.
     *
     * @param route derived route class (UNKNOWN for any unspecified raw value).
     * @param isMuted current framework mute state.
     * @param bluetoothSupported whether Bluetooth is in the supported route mask.
     * @param userMuteToggled whether the user toggled mute on this call.
     * @param alreadyRepaired whether the one-shot assert was already consumed for this call.
     */
    fun decide(
        route: RouteClass,
        isMuted: Boolean,
        bluetoothSupported: Boolean,
        userMuteToggled: Boolean,
        alreadyRepaired: Boolean
    ): Decision {
        if (alreadyRepaired) {
            return Decision(clearMute = false, resetRouteToEarpiece = false, consumeAssert = false)
        }

        val clearMute = isMuted && !userMuteToggled
        // Only UNKNOWN/unspecified routes are repaired to earpiece. Explicit user/device
        // routes (SPEAKER, WIRED_HEADSET, BLUETOOTH) are never clobbered. The Bluetooth
        // supported-mask exemption is preserved: when BT is supported, do not force earpiece
        // even for an unknown route (a paired headset may be intentional).
        val resetRouteToEarpiece = route == RouteClass.UNKNOWN && !bluetoothSupported

        val needsRepair = clearMute || resetRouteToEarpiece
        return Decision(
            clearMute = clearMute,
            resetRouteToEarpiece = resetRouteToEarpiece,
            consumeAssert = needsRepair
        )
    }
}

/**
 * Route class derived from the raw Telecom CallAudioState route int.
 *
 * Moved from the CellularCallManager member in #17 slice15. The CallAudioState
 * ROUTE_* constants are inlined as literals verified with javap against
 * android.jar: 1 = ROUTE_EARPIECE, 2 = ROUTE_BLUETOOTH, 4 = ROUTE_WIRED_HEADSET,
 * 8 = ROUTE_SPEAKER. Literals carry no deprecated-API reference, so no
 * DEPRECATION suppression is needed.
 */
fun routeClass(route: Int): CellularAudioAssertPolicy.RouteClass = when (route) {
    1 -> CellularAudioAssertPolicy.RouteClass.EARPIECE
    8 -> CellularAudioAssertPolicy.RouteClass.SPEAKER
    4 -> CellularAudioAssertPolicy.RouteClass.WIRED_HEADSET
    2 -> CellularAudioAssertPolicy.RouteClass.BLUETOOTH
    // Raw framework values without a compile-SDK constant reference here:
    // 5 = ROUTE_WIRED_OR_EARPIECE, 16 = ROUTE_STREAMING (#177 residual).
    // Both are real routes and must never classify as UNKNOWN (the only
    // reset-eligible class).
    5 -> CellularAudioAssertPolicy.RouteClass.WIRED_OR_EARPIECE
    16 -> CellularAudioAssertPolicy.RouteClass.STREAMING
    else -> CellularAudioAssertPolicy.RouteClass.UNKNOWN
}
