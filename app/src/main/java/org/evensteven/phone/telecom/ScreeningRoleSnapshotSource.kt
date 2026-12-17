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
        val sdk = Build.VERSION.SDK_INT
        val roleAvailable: Boolean
        val roleHeld: Boolean
        // Every RoleManager reference stays inside this API 29+ branch (the
        // same shape as DefaultDialerHelper); below it nothing is held.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            roleAvailable = roleManager?.isRoleAvailable(ScreeningRoleOptIn.ROLE_CALL_SCREENING) == true
            roleHeld = roleManager?.isRoleHeld(ScreeningRoleOptIn.ROLE_CALL_SCREENING) == true
        } else {
            roleAvailable = false
            roleHeld = false
        }
        return screeningRoleSnapshot(
            nowMs = nowMs,
            sdkInt = sdk,
            roleAvailable = roleAvailable,
            roleHeld = roleHeld,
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
 * coordinator gates on; below [ScreeningRoleOptIn.MIN_SDK] nothing is held.
 */
internal fun screeningRoleSnapshot(
    nowMs: Long,
    sdkInt: Int,
    roleAvailable: Boolean,
    roleHeld: Boolean,
): RoleSnapshot {
    val supported = sdkInt >= ScreeningRoleOptIn.MIN_SDK
    val held = supported && roleHeld
    return RoleSnapshot(
        takenAtMs = nowMs,
        sdkInt = sdkInt,
        roleAvailable = supported && roleAvailable,
        roleHeld = held,
        ownComponentEligible = held,
        screeningPermissionGranted = held,
    )
}
