package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallPhase

/**
 * Boundary mapping from Telecom call-state ints to the pure model.
 *
 * Moved here from a private `CellularCallManager` member (#17 slice14). The
 * literals mirror `android.telecom.Call.STATE_*` (verified with javap against
 * android.jar): STATE_DIALING=1, STATE_RINGING=2, STATE_HOLDING=3,
 * STATE_ACTIVE=4, STATE_DISCONNECTED=7, STATE_CONNECTING=9,
 * STATE_DISCONNECTING=10. Unknown states map to [CallPhase.CONNECTING].
 */
fun mapPhase(state: Int): CallPhase = when (state) {
    2 -> CallPhase.INCOMING // Call.STATE_RINGING
    1 -> CallPhase.DIALING // Call.STATE_DIALING
    9 -> CallPhase.CONNECTING // Call.STATE_CONNECTING
    11 -> CallPhase.CONNECTING // Call.STATE_SELECT_PHONE_ACCOUNT (#895): act via chooser, do not sit idle
    4 -> CallPhase.ACTIVE // Call.STATE_ACTIVE
    3 -> CallPhase.ON_HOLD // Call.STATE_HOLDING
    10 -> CallPhase.DISCONNECTING // Call.STATE_DISCONNECTING
    7 -> CallPhase.ENDED // Call.STATE_DISCONNECTED
    else -> CallPhase.CONNECTING
}
