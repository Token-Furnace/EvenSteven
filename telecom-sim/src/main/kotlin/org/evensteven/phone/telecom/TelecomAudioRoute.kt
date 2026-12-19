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
