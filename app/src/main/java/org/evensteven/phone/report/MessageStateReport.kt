package org.evensteven.phone.report

import android.Manifest
import android.app.AppOpsManager
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.Telephony
import org.evensteven.phone.sms.MessageLoadDiagnostics

/**
 * Issue #1509: the "Messages" part of a problem report. Fixed words, counts and
 * exception class names only.
 */
object MessageStateReport {

    /** Cheap and never touches the message store, so it cannot hang with it. */
    fun state(context: Context): String = buildList {
        add("Default SMS app: ${role(context, RoleManager.ROLE_SMS)}, phone app: ${role(context, RoleManager.ROLE_DIALER)}")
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
    fun storeCounts(context: Context): String =
        "Store: SMS ${count(context, Telephony.Sms.CONTENT_URI)}, MMS ${count(context, Telephony.Mms.CONTENT_URI)}"

    private fun count(context: Context, uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { "${it.count} rows" }
            ?: "null_cursor"
    } catch (e: Exception) {
        e.javaClass.simpleName
    }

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
