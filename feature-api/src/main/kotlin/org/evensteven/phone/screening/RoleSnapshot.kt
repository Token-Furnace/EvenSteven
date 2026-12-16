package org.evensteven.phone.screening

/** Immutable role snapshot; [takenAtMs] lets the coordinator detect staleness. */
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
)

fun interface RoleSnapshotSource {
    fun snapshot(nowMs: Long): RoleSnapshot
}
