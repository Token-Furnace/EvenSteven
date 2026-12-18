package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.util.Log
import org.evensteven.phone.R
import org.evensteven.phone.sms.AndroidSmsProviderGateway
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.smsinbound.InboundAlertMode

private const val SMS_ROLE_LOG_TAG = "SmsRoleProof"

/**
 * Production attribution logger for the SMS role proof paths. Lines stay
 * category-only, and a logging failure must never escape an instrumented path.
 */
internal val smsRoleLogger: (String) -> Unit = { line ->
    runCatching { Log.w(SMS_ROLE_LOG_TAG, line) }
}

internal fun deliverOnAndroid(
    context: Context,
    complete: IntakeOutcome.Complete,
    log: (String) -> Unit = smsRoleLogger,
) {
    val role = AndroidSmsRoleGate(context)
    when (role.checkHeld("delivery_runtime", log)) {
        GateCheck.HELD -> Unit
        GateCheck.ROLE_LOST -> {
            log.logSafely("ROLE_LOST category=delivery_runtime")
            return
        }
        GateCheck.EXCEPTION -> return // gate_exception already logged
    }
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        val store = SqliteSmsStore(sql)
        val journal = SqliteDeliveryJournal(sql)
        val gateway = AndroidSmsProviderGateway(context.contentResolver, role)
        // Explicit SAVED_SENDERS_ONLY preserves the proof demo's
        // saved-only alerting (previously ALL's effective behavior,
        // issue #39); ALL would now alert unsaved senders too.
        DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = InboundAlertMode.SAVED_SENDERS_ONLY,
        ) { tag ->
            when (role.checkHeld("delivery_runtime", log)) {
                GateCheck.HELD -> postPrivateSmsAlert(context, tag)
                GateCheck.ROLE_LOST -> {
                    log.logSafely("ROLE_LOST category=delivery_runtime")
                    false
                }
                GateCheck.EXCEPTION -> false // gate_exception already logged
            }
        }.deliver(complete)
    }
}

private class AndroidSmsProofDatabase(context: Context) :
    SQLiteOpenHelper(context, "sms-delivery-proof-v1.db", null, 1) {
    // Each donor schema runs in a transaction on the same private connection.
    override fun onCreate(db: SQLiteDatabase) = Unit
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("unexpected SMS proof database version")
    }
}

private class SmsProofSqlDatabase(private val database: SQLiteDatabase) : SqlDatabase {
    override fun execute(sql: String, args: List<Any?>): Int {
        if (args.isEmpty()) {
            database.execSQL(sql)
            return 0
        }
        return database.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                when (value) {
                    null -> statement.bindNull(index + 1)
                    is Number -> statement.bindLong(index + 1, value.toLong())
                    is String -> statement.bindString(index + 1, value)
                    else -> error("unsupported SMS proof bind value")
                }
            }
            statement.executeUpdateDelete()
        }
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        database.rawQuery(sql, args.map { requireNotNull(it).toString() }.toTypedArray()).use { cursor ->
            val names = cursor.columnNames
            buildList {
                while (cursor.moveToNext()) {
                    add(names.indices.associate { index ->
                        names[index] to when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                            else -> error("unsupported SMS proof column type")
                        }
                    })
                }
            }
        }

    override fun <T> transaction(block: () -> T): T {
        database.beginTransaction()
        return try {
            val result = block()
            database.setTransactionSuccessful()
            result
        } finally {
            database.endTransaction()
        }
    }
}

private fun postPrivateSmsAlert(context: Context, tag: String): Boolean {
    if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
        Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    val channel = "sms_saved_proof"
    val title = context.getString(R.string.tab_messages)
    manager.createNotificationChannel(NotificationChannel(channel, title, NotificationManager.IMPORTANCE_DEFAULT))
    val settings = manager.getNotificationChannel(channel) ?: return false
    if (settings.importance == NotificationManager.IMPORTANCE_NONE) return false
    val notification = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(title)
        .setVisibility(Notification.VISIBILITY_SECRET)
        .build()
    if (!AndroidSmsRoleGate(context).isHeld() ||
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
    ) return false
    manager.notify(tag, 1, notification)
    return true
}
