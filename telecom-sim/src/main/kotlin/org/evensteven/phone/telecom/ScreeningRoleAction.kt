package org.evensteven.phone.telecom

import org.evensteven.phone.screening.RoleSnapshot
import org.evensteven.phone.screening.ScreeningRoleOptIn

/**
 * What the app should do about the independent CALL_SCREENING role.
 *
 * This decision is deliberately separate from the default-dialer, phone and
 * SMS roles: screening is opt-in and never changes those defaults.
 *
 * Moved to :telecom-sim in #17 slice18.
 */
enum class ScreeningRoleAction {
    /** Role is available but not held: an explicit request entry point may be shown. */
    REQUEST_SCREENING,

    /**
     * Supported SDK, role not held, but RoleManager reports the role as
     * unavailable (observed on Samsung: isRoleAvailable=false while the
     * role is grantable). The in-app role request cannot be created, so
     * offer the system Default-apps settings screen instead.
     */
    OPEN_DEFAULT_APPS_SETTINGS,

    /** Role already held: screening may run; there is nothing to request. */
    ALREADY_HELD,

    /** SDK too old: no screening role exists and nothing may be offered. */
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
 * Unsupported SDK wins first. Held then wins over availability: some OEMs
 * (Samsung, device-verified) report isRoleAvailable=false for
 * CALL_SCREENING even while the role is held or grantable, so availability
 * must never hide an already-held role. Supported, not held and
 * unavailable routes to the system Default-apps settings screen; only
 * supported, available and not held may produce a role-request intent.
 */
fun decideScreeningRoleAction(state: ScreeningRoleState): ScreeningRoleAction = when {
    !state.supported -> ScreeningRoleAction.UNAVAILABLE
    state.roleHeld -> ScreeningRoleAction.ALREADY_HELD
    state.roleAvailable -> ScreeningRoleAction.REQUEST_SCREENING
    else -> ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS
}
