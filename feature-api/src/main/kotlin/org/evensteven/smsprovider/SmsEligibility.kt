package org.evensteven.smsprovider

/**
 * Immutable snapshot of the facts the SMS eligibility policy needs.
 *
 * Produced by a platform adapter (deferred); this pure type carries no
 * Android dependency. [wasHeld] is whether the role was previously held, so
 * a later loss can be told apart from never having held it.
 */
data class SmsRoleSnapshot(
    val roleSupported: Boolean,
    val roleAvailable: Boolean,
    val roleHeld: Boolean,
    val wasHeld: Boolean,
    val permissionsGranted: Boolean,
)

/** Carrier SMS eligibility, collapsed to the five issue #38 states. */
enum class SmsEligibility {
    UNAVAILABLE,
    NOT_HELD,
    MISSING_PERMISSION,
    READY,
    REVOKED,
}

/**
 * Pure eligibility policy for a [SmsRoleSnapshot]:
 *
 * - `!roleSupported || !roleAvailable` -> [SmsEligibility.UNAVAILABLE]
 * - `roleHeld && permissionsGranted` -> [SmsEligibility.READY]
 * - `roleHeld && !permissionsGranted` -> [SmsEligibility.MISSING_PERMISSION]
 * - `!roleHeld && wasHeld` -> [SmsEligibility.REVOKED]
 * - otherwise -> [SmsEligibility.NOT_HELD]
 *
 * Precedence: UNAVAILABLE beats every other state, including a held role.
 * When the role is held, [SmsRoleSnapshot.wasHeld] is irrelevant, so
 * MISSING_PERMISSION and REVOKED are disjoint. When the role is not held,
 * [SmsRoleSnapshot.permissionsGranted] does not change the state; only
 * [SmsRoleSnapshot.wasHeld] distinguishes REVOKED from NOT_HELD.
 *
 * Exceptions are NOT modeled here: collapsing a platform failure into a
 * snapshot is the (deferred) adapter's responsibility, not this predicate's.
 * No per-operation helpers are defined either, because which permissions
 * each operation (receive, provider write, send) needs is not yet modeled.
 */
fun eligibilityOf(s: SmsRoleSnapshot): SmsEligibility = when {
    !s.roleSupported || !s.roleAvailable -> SmsEligibility.UNAVAILABLE
    s.roleHeld && s.permissionsGranted -> SmsEligibility.READY
    s.roleHeld && !s.permissionsGranted -> SmsEligibility.MISSING_PERMISSION
    !s.roleHeld && s.wasHeld -> SmsEligibility.REVOKED
    else -> SmsEligibility.NOT_HELD
}
