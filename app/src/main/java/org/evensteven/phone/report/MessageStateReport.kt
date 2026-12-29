package org.evensteven.phone.report

import android.Manifest
import android.app.AppOpsManager
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import org.evensteven.phone.sms.MessageLoadDiagnostics
import org.evensteven.phone.sms.SmsStoreCounts

/**
 * Issue #1509: the "Messages" part of a problem report. Fixed words, counts and
 * exception class names only.
 */
object MessageStateReport {

    /** Cheap and never touches the message store, so it cannot hang with it. */
    fun state(context: Context): String = buildList {
        add("Default SMS app: ${SmsStoreCounts.role(context)}, phone app: ${role(context, RoleManager.ROLE_DIALER)}")
        add("Permissions: " + listOf(
            "READ_SMS" to Manifest.permission.READ_SMS,
            "RECEIVE_SMS" to Manifest.permission.RECEIVE_SMS,
            "SEND_SMS" to Manifest.permission.SEND_SMS,
            "READ_CONTACTS" to Manifest.permission.READ_CONTACTS,
            "READ_PHONE_STATE" to Manifest.permission.READ_PHONE_STATE,
        ).joinToString { (name, permission) ->
            "$name ${if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) "yes" else "no"}"
        })
        add("App op READ_SMS: ${readSmsOp(context)}")
        add("Heap limit: ${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MB")
        addAll(MessageLoadDiagnostics.shared.lines())
    }.joinToString("\n")

    /** Row counts asked for separately from the app's own load. Call off the main thread. */
    fun storeCounts(context: Context): String = SmsStoreCounts.storeCounts(context)

    private fun role(context: Context, role: String): String = runCatching {
        if (context.getSystemService(RoleManager::class.java).isRoleHeld(role)) "yes" else "no"
    }.getOrElse { it.javaClass.simpleName }

    private fun readSmsOp(context: Context): String = runCatching {
        when (
            context.getSystemService(AppOpsManager::class.java)
                .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_READ_SMS, Process.myUid(), context.packageName)
        ) {
            AppOpsManager.MODE_ALLOWED -> "allowed"
            AppOpsManager.MODE_IGNORED -> "ignored"
            AppOpsManager.MODE_DEFAULT -> "default"
            else -> "denied"
        }
    }.getOrElse { it.javaClass.simpleName }
}
