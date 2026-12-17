package org.evensteven.smsprovider

/**
 * Immutable snapshot of the facts the SMS eligibility policy needs.
 *
 * Produced by a platform adapter; this pure type carries no Android
 * dependency. [wasHeld] is whether the role was previously held, so a later
 * loss can be told apart from never having held it. [observationFailed]
 * (issue #38 F2) records that the observation itself failed -- a missing
 * service, an exception, or a query that was never made -- as opposed to an
 * answered `false`; the other fields then carry placeholder values and must
 * not be read as answers. It defaults to `false`, preserving every
 * construction made before F2.
 */
data class SmsRoleSnapshot(
    val roleSupported: Boolean,
    val roleAvailable: Boolean,
    val roleHeld: Boolean,
    val wasHeld: Boolean,
    val permissionsGranted: Boolean,
    val observationFailed: Boolean = false,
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
 * - `observationFailed` -> [SmsEligibility.UNAVAILABLE]
 * - `!roleSupported || !roleAvailable` -> [SmsEligibility.UNAVAILABLE]
 * - `roleHeld && permissionsGranted` -> [SmsEligibility.READY]
 * - `roleHeld && !permissionsGranted` -> [SmsEligibility.MISSING_PERMISSION]
 * - `!roleHeld && wasHeld` -> [SmsEligibility.REVOKED]
 * - otherwise -> [SmsEligibility.NOT_HELD]
 *
 * Precedence: a failed observation beats every other state, and
 * UNAVAILABLE beats every remaining state, including a held role. When the
 * role is held, [SmsRoleSnapshot.wasHeld] is irrelevant, so
 * MISSING_PERMISSION and REVOKED are disjoint. When the role is not held,
 * [SmsRoleSnapshot.permissionsGranted] does not change the state; only
 * [SmsRoleSnapshot.wasHeld] distinguishes REVOKED from NOT_HELD.
 *
 * How a platform failure is detected is the adapter's responsibility; this
 * predicate only reads the resulting [SmsRoleSnapshot.observationFailed]
 * flag. No per-operation helpers are defined either, because which
 * permissions each operation (receive, provider write, send) needs is not
 * yet modeled.
 */
fun eligibilityOf(s: SmsRoleSnapshot): SmsEligibility = when {
    s.observationFailed -> SmsEligibility.UNAVAILABLE
    !s.roleSupported || !s.roleAvailable -> SmsEligibility.UNAVAILABLE
    s.roleHeld && s.permissionsGranted -> SmsEligibility.READY
    s.roleHeld && !s.permissionsGranted -> SmsEligibility.MISSING_PERMISSION
    !s.roleHeld && s.wasHeld -> SmsEligibility.REVOKED
    else -> SmsEligibility.NOT_HELD
}

/**
 * Builds a [SmsRoleSnapshot] from primitive observations (issue #38 F2).
 *
 * The platform adapter reports what it could actually observe; this pure
 * mapper decides how partial observations are represented in the snapshot's
 * non-null booleans:
 *
 * - [roleSupported] is the caller's encoding of "SMS role APIs exist on
 *   this device" (the adapter passes `false` below API 29). This mapper
 *   deliberately takes no `sdkInt`, keeping the F1 snapshot shape.
 * - A `null` [roleAvailable] or [roleHeld] means that query was never made
 *   or its result is unknown. It cannot be stored as an answered `false`,
 *   so it maps to `observationFailed = true` with a `false` placeholder;
 *   [eligibilityOf] then yields UNAVAILABLE instead of mistaking the
 *   missing query for NOT_HELD or REVOKED.
 * - An explicit [observationFailed] dominates: the remaining fields are
 *   carried as passed, but the eligibility is UNAVAILABLE regardless.
 */
fun smsRoleSnapshotOf(
    roleSupported: Boolean,
    roleAvailable: Boolean?,
    roleHeld: Boolean?,
    wasHeld: Boolean,
    permissionsGranted: Boolean,
    observationFailed: Boolean = false,
): SmsRoleSnapshot = SmsRoleSnapshot(
    roleSupported = roleSupported,
    roleAvailable = roleAvailable ?: false,
    roleHeld = roleHeld ?: false,
    wasHeld = wasHeld,
    permissionsGranted = permissionsGranted,
    observationFailed = observationFailed || roleAvailable == null || roleHeld == null,
)
