package org.evensteven.phone.sms.flightrecorder

import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Telephony
import org.evensteven.phone.flightrecorder.FlightRawSnapshot
import org.evensteven.phone.flightrecorder.FlightSmsPackage
import org.evensteven.phone.flightrecorder.FlightSmsStateReader
import org.evensteven.phone.flightrecorder.HooksBroadcastReceiver

/** Read-only carrier SMS state for the flight recorder; compiled into smsRoleProof builds only. */
class ProofFlightSmsStateReader : FlightSmsStateReader {

    override fun roleHeld(context: Context): Boolean? {
        // RoleManager is API 29+; there is no SMS role to report below it.
        if (Build.VERSION.SDK_INT < 29) return null
        val roles = context.getSystemService(RoleManager::class.java) ?: return null
        return runCatching { roles.isRoleHeld(RoleManager.ROLE_SMS) }.getOrNull()
    }

    override fun defaultPackage(context: Context): FlightSmsPackage? =
        runCatching { FlightSmsPackage(Telephony.Sms.getDefaultSmsPackage(context)) }.getOrNull()

    override fun rawTable(context: Context, nowWallMs: Long): FlightRawSnapshot = try {
        val uri = Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, "raw")
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val dateIdx = cursor.getColumnIndex("date")
            var oldest: Long? = null
            while (cursor.moveToNext()) {
                if (dateIdx >= 0 && !cursor.isNull(dateIdx)) {
                    val age = nowWallMs - cursor.getLong(dateIdx)
                    oldest = maxOf(oldest ?: age, age)
                }
            }
            FlightRawSnapshot(rows = cursor.count, oldestAgeMs = oldest)
        } ?: FlightRawSnapshot(null, null, "query returned null")
    } catch (t: Throwable) {
        FlightRawSnapshot(null, null, "${t.javaClass.simpleName}: ${t.message}")
    }

    override fun registerDefaultPackageReceiver(
        context: Context,
        receiver: HooksBroadcastReceiver,
        handler: Handler?,
    ): BroadcastReceiver {
        val androidReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val extras = mutableMapOf<String, Any?>()
                @Suppress("DEPRECATION")
                intent.extras?.keySet()?.forEach { k -> extras[k] = intent.extras?.get(k) }
                extras.remove(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP)
                    ?.let { extras[FlightSmsStateReader.KEY_IS_DEFAULT_APP] = it }
                receiver.onReceive(intent.action ?: "", extras)
            }
        }
        val filter = IntentFilter(Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED)
        context.registerReceiver(androidReceiver, filter, null, handler)
        return androidReceiver
    }
}
