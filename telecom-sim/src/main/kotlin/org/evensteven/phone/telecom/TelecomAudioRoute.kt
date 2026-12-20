package org.evensteven.phone.telecom

import org.evensteven.phone.model.AudioRoute

/**
 * Boundary mapping from Telecom audio-route ints to the pure model.
 *
 * Moved here from a private `CellularCallManager` member (#17 slice16). The
 * literals mirror `android.telecom.CallAudioState.ROUTE_*` (verified with
 * javap against android.jar): ROUTE_SPEAKER=8, ROUTE_BLUETOOTH=2,
 * ROUTE_WIRED_HEADSET=4. Anything else maps to [AudioRoute.EARPIECE].
 */
fun mapRoute(route: Int): AudioRoute = when (route) {
    8 -> AudioRoute.SPEAKER // CallAudioState.ROUTE_SPEAKER
    2 -> AudioRoute.BLUETOOTH // CallAudioState.ROUTE_BLUETOOTH
    4 -> AudioRoute.WIRED_HEADSET // CallAudioState.ROUTE_WIRED_HEADSET
    else -> AudioRoute.EARPIECE
}

/**
 * Supported routes from a Telecom `supportedRouteMask` bitmask.
 *
 * Moved here from a private `CellularCallManager` member (#17 slice17). These
 * are bit flags in `supportedRouteMask`, and the literals mirror
 * `android.telecom.CallAudioState.ROUTE_*` (verified with javap against
 * android.jar): ROUTE_EARPIECE=1, ROUTE_SPEAKER=8, ROUTE_BLUETOOTH=2,
 * ROUTE_WIRED_HEADSET=4.
 */
fun supportedRoutes(mask: Int): Set<AudioRoute> = buildSet {
    if ((mask and 1) != 0) add(AudioRoute.EARPIECE) // CallAudioState.ROUTE_EARPIECE
    if ((mask and 8) != 0) add(AudioRoute.SPEAKER) // CallAudioState.ROUTE_SPEAKER
    if ((mask and 2) != 0) add(AudioRoute.BLUETOOTH) // CallAudioState.ROUTE_BLUETOOTH
    if ((mask and 4) != 0) add(AudioRoute.WIRED_HEADSET) // CallAudioState.ROUTE_WIRED_HEADSET
}

/**
 * Raw-int audio-state kernel extracted from CellularCallManager's
 * `logAudioStateTransition` (#17 slice21): map the Telecom route int and the
 * supported-route mask, keep the mute flag. The Android `CallAudioState`
 * shell, throttle and `Log.w` stay in :app.
 */
fun audioStateOf(route: Int, muted: Boolean, supportedRouteMask: Int): LoggedAudioState =
    LoggedAudioState(
        route = mapRoute(route),
        muted = muted,
        supported = supportedRoutes(supportedRouteMask)
    )

/**
 * Inverse of [mapRoute]: the Telecom route code for a pure [AudioRoute].
 *
 * The literals mirror `android.telecom.CallAudioState.ROUTE_*` (javap-verified
 * slices16/17, re-confirmed against android.jar): ROUTE_EARPIECE=1,
 * ROUTE_SPEAKER=8, ROUTE_BLUETOOTH=2, ROUTE_WIRED_HEADSET=4.
 * Extracted from `CellularCallManager.selectAudioRoute` (#17 slice22); the
 * Android `InCallService.setAudioRoute` shell stays in :app.
 */
fun routeCode(route: AudioRoute): Int = when (route) {
    AudioRoute.EARPIECE -> 1 // CallAudioState.ROUTE_EARPIECE
    AudioRoute.SPEAKER -> 8 // CallAudioState.ROUTE_SPEAKER
    AudioRoute.BLUETOOTH -> 2 // CallAudioState.ROUTE_BLUETOOTH
    AudioRoute.WIRED_HEADSET -> 4 // CallAudioState.ROUTE_WIRED_HEADSET
}
