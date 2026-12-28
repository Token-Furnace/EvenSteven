package org.evensteven.phone.screening

/**
 * Immutable role snapshot; [takenAtMs] lets the coordinator detect staleness.
 * [sdkInt] is informational only at the API 33 floor (#851): no gate reads it.
 */
data class RoleSnapshot(
    val takenAtMs: Long,
    val sdkInt: Int,
    val roleAvailable: Boolean,
    val roleHeld: Boolean,
    val ownComponentEligible: Boolean,
    /**
     * Whether the screening permission is currently granted. Defaults to
     * `true` so existing call sites/tests that predate the permission check stay
     * source-compatible; a production snapshot must supply the real value.
     */
    val screeningPermissionGranted: Boolean = true,
    /**
     * SMS role (ROLE_SMS) held status, independent of CALL_SCREENING role.
     * Defaults to `false` so SMS screening fails open by default unless
     * explicitly set. This ensures call screening state never affects SMS.
     */
    val smsRoleHeld: Boolean = false,
) {
    /**
     * Convenience function to check SMS role from the snapshot.
     * Mirrors ScreeningRoleOptIn.smsRoleHeld() but on the snapshot data.
     */
    fun isSmsRoleHeld(): Boolean = smsRoleHeld
}

fun interface RoleSnapshotSource {
    fun snapshot(nowMs: Long): RoleSnapshot
}
