package org.evensteven.phone.telecom

import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import org.evensteven.phone.screening.RoleSnapshot
import org.evensteven.phone.screening.RoleSnapshotSource
import org.evensteven.phone.screening.ScreeningRoleOptIn

/**
 * Synchronous role/permission snapshot for the screening coordinator.
 *
 * RoleManager queries are local system-service calls (no disk, network or
 * app-held lock), so taking one inside onScreenCall is bounded and safe. The
 * coordinator takes at most two per call and fails open on staleness.
 */
internal class ScreeningRoleSnapshotSource(private val context: Context) : RoleSnapshotSource {

    override fun snapshot(nowMs: Long): RoleSnapshot {
        val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
        return screeningRoleSnapshot(
            nowMs = nowMs,
            sdkInt = Build.VERSION.SDK_INT,
            roleAvailable = roleManager?.isRoleAvailable(ScreeningRoleOptIn.ROLE_CALL_SCREENING) == true,
            roleHeld = roleManager?.isRoleHeld(ScreeningRoleOptIn.ROLE_CALL_SCREENING) == true,
        )
    }
}

/**
 * Pure part of the snapshot.
 *
 * The CALL_SCREENING role is exclusive and the manifest declares one screening
 * service, so its holder is also the eligible component. There is no separate
 * public runtime "screening" permission (BIND_SCREENING_SERVICE belongs to the
 * system that binds us), so the role is the app-side authorization the
 * coordinator gates on. RoleManager is API 29+ and the app floor is 33
 * (#851), so support is unconditional; [RoleSnapshot.sdkInt] is kept as
 * informational data only.
 */
internal fun screeningRoleSnapshot(
    nowMs: Long,
    sdkInt: Int,
    roleAvailable: Boolean,
    roleHeld: Boolean,
): RoleSnapshot {
    return RoleSnapshot(
        takenAtMs = nowMs,
        sdkInt = sdkInt,
        roleAvailable = roleAvailable,
        roleHeld = roleHeld,
        ownComponentEligible = roleHeld,
        screeningPermissionGranted = roleHeld,
    )
}
