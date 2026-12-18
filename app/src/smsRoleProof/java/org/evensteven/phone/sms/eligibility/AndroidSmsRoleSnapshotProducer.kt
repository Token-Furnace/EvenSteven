package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsprovider.SmsRoleSnapshot
import org.evensteven.smsprovider.smsRoleSnapshotOf

/**
 * Read-only Android producer of [SmsRoleSnapshot] for the SMS role (issue
 * #38 F2, proof flavour only).
 *
 * On API 29+ it observes [RoleManager.isRoleAvailable] and
 * [RoleManager.isRoleHeld] for `ROLE_SMS`; it never requests the role. A
 * missing service or an exception from either query becomes an
 * observation-failed snapshot (`roleHeld=false`,
 * `permissionsGranted=false`), never an answered "not held". Below API 29
 * the role is unsupported and `RoleManager` is never touched.
 *
 * `permissionsGranted` requires both `RECEIVE_SMS` and `SEND_SMS` to be
 * granted; the proof manifest declares neither, so this honestly reports
 * `false` there. An exception from the permission check is likewise an
 * observation failure.
 *
 * [SmsRoleSnapshot.wasHeld] memory is in-process only: a shared
 * [AtomicBoolean] is set whenever the role is observed held and survives
 * producer/gate recreation within the process, but not process death.
 * Persisting it across restarts is deferred.
 */
class AndroidSmsRoleSnapshotProducer(private val context: Context) {

    fun snapshot(): SmsRoleSnapshot =
        snapshotProof().also { syncComponents(it.roleHeld) }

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

    /**
     * Component enablement switch (#38 model): carrier components are
     * enabled only while the SMS role is held. Change-detected so steady
     * state performs no PackageManager IPC; first snapshot always syncs
     * (initial value null). Failures are category-only and never break
     * the snapshot answer.
     */
    private fun syncComponents(held: Boolean) {
        if (lastSynced.getAndSet(held) == held) return
        val state = if (held) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        for (name in CARRIER_COMPONENTS) {
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context.packageName, name),
                    state,
                    PackageManager.DONT_KILL_APP,
                )
            }.onFailure {
                // Category-only; mirror smsRoleLogger (proof flavor) without
                // depending on it from this now-main source set.
                runCatching { android.util.Log.w("SmsRoleProof", "COMPONENT_SYNC_FAILED category=sms_role") }
            }
        }
    }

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
        val lastSynced = AtomicReference<Boolean?>(null)
        val CARRIER_COMPONENTS = listOf(
            "org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver",
            "org.evensteven.phone.sms.eligibility.MmsDeliveryEligibilityReceiver",
            "org.evensteven.phone.sms.eligibility.ComposeEligibilityActivity",
            "org.evensteven.phone.sms.eligibility.RespondEligibilityService",
        )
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
