package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsprovider.SmsRoleSnapshot
import org.evensteven.smsprovider.smsRoleSnapshotOf

/**
 * Read-only Android producer of [SmsRoleSnapshot] for the SMS role (issue
 * #38 F2, part of the normal app).
 *
 * On API 29+ it observes [RoleManager.isRoleAvailable] and
 * [RoleManager.isRoleHeld] for `ROLE_SMS`; it never requests the role. A
 * missing service or an exception from either query becomes an
 * observation-failed snapshot (`roleHeld=false`,
 * `permissionsGranted=false`), never an answered "not held". Below API 29
 * the role is unsupported and `RoleManager` is never touched.
 *
 * `permissionsGranted` requires both `RECEIVE_SMS` and `SEND_SMS` to be
 * granted; the manifest declares them as the role-eligible surface, and
 * Android grants them together with the default-SMS role. An exception
 * from the permission check is likewise an observation failure.
 *
 * [SmsRoleSnapshot.wasHeld] memory is in-process only: a shared
 * [AtomicBoolean] is set whenever the role is observed held and survives
 * producer/gate recreation within the process, but not process death.
 * Persisting it across restarts is deferred.
 */
class AndroidSmsRoleSnapshotProducer(private val context: Context) {

    fun snapshot(): SmsRoleSnapshot = snapshotProof()

    private fun snapshotProof(): SmsRoleSnapshot {
        // Null means the permission check itself failed to answer.
        val permissionsGranted = runCatching {
            context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = runCatching {
                context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            }.getOrNull() ?: return observationFailedSnapshot()
            val roles = runCatching {
                roleManager.isRoleAvailable(RoleManager.ROLE_SMS) to
                    roleManager.isRoleHeld(RoleManager.ROLE_SMS)
            }.getOrNull() ?: return observationFailedSnapshot()
            val (roleAvailable, roleHeld) = roles
            if (roleHeld) lastHeld.set(true)
            return smsRoleSnapshotOf(
                roleSupported = true,
                roleAvailable = roleAvailable,
                roleHeld = roleHeld,
                wasHeld = lastHeld.get(),
                permissionsGranted = permissionsGranted ?: false,
                observationFailed = permissionsGranted == null,
            )
        }
        return smsRoleSnapshotOf(
            roleSupported = false,
            roleAvailable = false,
            roleHeld = false,
            wasHeld = lastHeld.get(),
            permissionsGranted = permissionsGranted ?: false,
            observationFailed = permissionsGranted == null,
        )
    }

    // NOTE: no component enable/disable sync here. Device L1 evidence
    // (2026-12-18) showed disabling components on not-held snapshots breaks
    // post-launch role grants (RoleManager eligibility re-checks component
    // state). Manifest enabled=true + per-entry role gates (receivers,
    // compose, respond all check held before any side effect) carry the
    // #38 posture instead; delivery broadcasts only reach the default
    // holder, and the offer/activity paths refuse when not held.

    private fun observationFailedSnapshot(): SmsRoleSnapshot = smsRoleSnapshotOf(
        roleSupported = true,
        roleAvailable = null,
        roleHeld = false,
        wasHeld = lastHeld.get(),
        permissionsGranted = false,
        observationFailed = true,
    )

    private companion object {
        val lastHeld = AtomicBoolean(false)
    }
}

/**
 * Boolean [SmsRoleGate] over an [AndroidSmsRoleSnapshotProducer] snapshot.
 *
 * Fail-closed exactly as before: a failed observation answers `false`,
 * while the snapshot itself keeps the failure distinct from "not held"
 * for audit consumers.
 */
class SnapshotSmsRoleGate(
    private val producer: AndroidSmsRoleSnapshotProducer,
) : SmsRoleGate {

    override fun isSmsRoleHeld(): Boolean =
        producer.snapshot().let { !it.observationFailed && it.roleHeld }
}
