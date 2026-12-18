package org.evensteven.phone.sms

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import org.evensteven.phone.sms.eligibility.AndroidSmsRoleSnapshotProducer
import org.evensteven.smsprovider.SmsRoleSnapshot

/**
 * Proof-flavor [SmsRoleSupport] (#38/#39 activation slice). Registered via
 * META-INF/services in the smsRoleProof source set; absent in release
 * builds, where the holder answers UNAVAILABLE without touching RoleManager.
 */
class ProofSmsRoleSupport : SmsRoleSupport {

    override fun snapshot(context: Context): SmsRoleSnapshot =
        AndroidSmsRoleSnapshotProducer(context).snapshot()

    override fun requestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_SMS) &&
                !roleManager.isRoleHeld(RoleManager.ROLE_SMS)
            ) {
                roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)
            } else {
                null
            }
        }.getOrNull()
    }
}
