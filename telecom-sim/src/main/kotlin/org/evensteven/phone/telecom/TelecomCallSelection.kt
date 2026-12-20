package org.evensteven.phone.telecom

/**
 * Chooses the primary call index from Telecom call states (#17 slice23).
 *
 * Priority, first match wins within each tier: ringing -> dialing/connecting
 * -> active -> holding -> first call. The literals mirror
 * `android.telecom.Call.STATE_*` (javap-verified against android.jar):
 * STATE_RINGING=2, STATE_DIALING=1, STATE_CONNECTING=9, STATE_ACTIVE=4,
 * STATE_HOLDING=3. Returns -1 for an empty list; otherwise always a valid
 * index (fallback 0 when no tier matches). Extracted from
 * `CellularCallManager.selectPrimaryCall`; the Android `Call` shell
 * (`stateCompat()` reads, index -> `Call`) stays in :app, and callers must
 * index the same list snapshot the states were read from.
 */
fun selectPrimaryCallIndex(states: List<Int>): Int {
    if (states.isEmpty()) return -1
    val ringing = states.indexOfFirst { it == 2 } // Call.STATE_RINGING
    if (ringing >= 0) return ringing
    val dialingOrConnecting =
        states.indexOfFirst { it == 1 || it == 9 } // Call.STATE_DIALING, Call.STATE_CONNECTING
    if (dialingOrConnecting >= 0) return dialingOrConnecting
    val active = states.indexOfFirst { it == 4 } // Call.STATE_ACTIVE
    if (active >= 0) return active
    val holding = states.indexOfFirst { it == 3 } // Call.STATE_HOLDING
    return if (holding >= 0) holding else 0
}
