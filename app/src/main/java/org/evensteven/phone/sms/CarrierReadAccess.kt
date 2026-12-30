package org.evensteven.phone.sms

import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.evensteven.smsprovider.SmsRoleGate

/**
 * #1509 state3 condition: another app is Android's default texting app, so the
 * carrier history reader fails closed (by design) and the list must say so.
 * Returns the other app's label (package name as fallback), null when
 * EvenSteven itself (or nothing) is the default texting app.
 */
fun defaultTextingAppOtherThanOwn(context: Context): String? =
    defaultTextingAppOtherThanOwn(AndroidSmsRoleGate(context)) { otherTextingAppLabel(context) }

internal fun defaultTextingAppOtherThanOwn(role: SmsRoleGate, lookup: () -> String?): String? =
    // After restart the smsto handler can disagree with the current SMS role.
    if (role.isSmsRoleHeld()) null else lookup()

private fun otherTextingAppLabel(context: Context): String? {
    val resolved = runCatching {
        val intent = Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:1"))
        context.packageManager.resolveActivity(
            intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
    }.getOrNull()
    val pkg = resolved?.takeIf { it.isNotBlank() }
        ?: runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
    if (pkg.isNullOrBlank() || pkg == context.packageName) return null
    val label = runCatching {
        context.packageManager.getApplicationLabel(
            context.packageManager.getApplicationInfo(pkg, 0)
        )?.toString()
    }.getOrNull()
    return label?.takeIf { it.isNotBlank() } ?: pkg
}

/**
 * #1509 state4 condition: Android's read app-op for texts. When it is off while
 * the permission is granted the query still succeeds — with an empty cursor,
 * the same as no messages — so the app checks it separately and shows state4,
 * never state2.
 */
fun textReadAccessAllowed(context: Context): Boolean {
    val ops = context.getSystemService(android.app.AppOpsManager::class.java) ?: return true
    return runCatching {
        ops.unsafeCheckOpNoThrow(
            android.app.AppOpsManager.OPSTR_READ_SMS,
            android.os.Process.myUid(),
            context.packageName,
        )
    }.getOrNull() == android.app.AppOpsManager.MODE_ALLOWED
}
