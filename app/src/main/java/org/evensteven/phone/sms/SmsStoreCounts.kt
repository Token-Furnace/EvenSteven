package org.evensteven.phone.sms

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsentStore

/** Role-, permission- and consent-gated aggregate diagnostics for the SMS store. */
internal object SmsStoreCounts {

    fun role(context: Context): String = runCatching {
        if (context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS)) "yes" else "no"
    }.getOrElse { it.javaClass.simpleName }

    fun storeCounts(context: Context): String = storeCounts(
        isSmsRoleHeld = {
            context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS)
        },
        hasReadSmsPermission = {
            context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        },
        textsConsentAgreed = { RoleConsentStore.isAgreed(context, RoleConsent.TEXTS) },
        querySms = { count(context, Telephony.Sms.CONTENT_URI) },
        queryMms = { count(context, Telephony.Mms.CONTENT_URI) },
    )

    /** Shared owner logic; provider callbacks are not reached unless every gate answers true. */
    internal fun storeCounts(
        isSmsRoleHeld: () -> Boolean,
        hasReadSmsPermission: () -> Boolean,
        textsConsentAgreed: () -> Boolean,
        querySms: () -> String,
        queryMms: () -> String,
    ): String {
        val allowed = runCatching {
            isSmsRoleHeld() && hasReadSmsPermission() && textsConsentAgreed()
        }.getOrDefault(false)
        if (!allowed) return "Store: not answered"
        return "Store: SMS ${query(querySms)}, MMS ${query(queryMms)}"
    }

    private fun query(query: () -> String): String = try {
        query()
    } catch (e: Exception) {
        e.javaClass.simpleName
    }

    private fun count(context: Context, uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { "${it.count} rows" }
            ?: "null_cursor"
    } catch (e: Exception) {
        e.javaClass.simpleName
    }
}
