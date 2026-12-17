package org.evensteven.phone.telecom

import org.evensteven.phone.screening.RoleSnapshot
import org.evensteven.phone.screening.ScreeningRoleOptIn

/**
 * What the app should do about the independent CALL_SCREENING role.
 *
 * This decision is deliberately separate from the default-dialer, phone and
 * SMS roles: screening is opt-in and never changes those defaults.
 */
enum class ScreeningRoleAction {
    /** Role is available but not held: an explicit request entry point may be shown. */
    REQUEST_SCREENING,

    /** Role already held: screening may run; there is nothing to request. */
    ALREADY_HELD,

    /** SDK too old or role unavailable: a request must never be offered. */
    UNAVAILABLE,
}

/**
 * Pure inputs for [decideScreeningRoleAction].
 *
 * Mirrors the three [RoleSnapshot] fields the request flow needs. [supported]
 * is `sdkInt >= ScreeningRoleOptIn.MIN_SDK`; below that no role exists.
 */
data class ScreeningRoleState(
    val supported: Boolean,
    val roleAvailable: Boolean,
    val roleHeld: Boolean,
) {
    companion object {
        fun fromSnapshot(snapshot: RoleSnapshot): ScreeningRoleState = ScreeningRoleState(
            supported = snapshot.sdkInt >= ScreeningRoleOptIn.MIN_SDK,
            roleAvailable = snapshot.roleAvailable,
            roleHeld = snapshot.roleHeld,
        )
    }
}

/**
 * Pure role-request decision.
 *
 * Support and availability win over ownership: on an unsupported SDK or a
 * device without the role, a stale "held" flag must never produce a request.
 */
fun decideScreeningRoleAction(state: ScreeningRoleState): ScreeningRoleAction = when {
    !state.supported || !state.roleAvailable -> ScreeningRoleAction.UNAVAILABLE
    state.roleHeld -> ScreeningRoleAction.ALREADY_HELD
    else -> ScreeningRoleAction.REQUEST_SCREENING
}
