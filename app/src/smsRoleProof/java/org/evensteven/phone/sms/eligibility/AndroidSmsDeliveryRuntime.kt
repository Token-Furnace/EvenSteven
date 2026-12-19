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
        // Overnight §1-B.5 (Steve decision): alert for ALL senders.
        // Screening suppression still applies upstream via
        // complete.alertAllowed (blocked/screened senders stay silent).
        DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = InboundAlertMode.ALL,
        ) { _tag ->
            when (role.checkHeld("delivery_runtime", log)) {
                GateCheck.HELD -> postCarrierSmsAlert(context, complete)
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

/**
 * Carrier SMS arrival alert (overnight §1-B.5): sender + text, tap
 * opens the carrier thread, inline reply sends on the same SIM.
 * Body text stays in the notification only — never logged (the
 * caller logs categories). VISIBILITY_PRIVATE keeps content off
 * the secure lockscreen while showing sender+text in the shade.
 */
internal const val CARRIER_REPLY_ACTION = "org.evensteven.phone.sms.CARRIER_REPLY"
internal const val CARRIER_REPLY_INPUT_KEY = "carrier_reply_text"
internal const val EXTRA_CARRIER_SUBSCRIPTION_ID = "carrier_subscription_id"
internal const val EXTRA_CARRIER_ADDRESS = "carrier_address"
internal const val EXTRA_CARRIER_NOTIF_ID = "carrier_notif_id"

private fun postCarrierSmsAlert(context: Context, complete: IntakeOutcome.Complete): Boolean = complete.message.let {
    postCarrierAlert(context, it.key.subscriptionId, it.key.sender, it.displayName, it.body)
}

internal fun postCarrierAlert(context: Context, subscriptionId: Int, sender: String, displayName: String?, body: String): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(
            channel,
            context.getString(R.string.tab_messages),
            NotificationManager.IMPORTANCE_DEFAULT,
        ),
    )
    if (manager.getNotificationChannel(channel)?.importance ==
        NotificationManager.IMPORTANCE_NONE
    ) return false

    val threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper
        .carrierThreadKey(subscriptionId, sender)
    val notifId = threadKey.hashCode()

    val openIntent = android.content.Intent(
        context,
        org.evensteven.phone.ui.MainActivity::class.java,
    ).apply {
        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val openPending = android.app.PendingIntent.getActivity(
        context, notifId, openIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    val replyIntent = android.content.Intent(CARRIER_REPLY_ACTION).apply {
        setClass(context, CarrierSmsReplyReceiver::class.java)
        putExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, subscriptionId)
        putExtra(EXTRA_CARRIER_ADDRESS, sender)
        putExtra(EXTRA_CARRIER_NOTIF_ID, notifId)
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val replyPending = android.app.PendingIntent.getBroadcast(
        context, notifId, replyIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_MUTABLE,
    )
    val replyAction = Notification.Action.Builder(
        android.R.drawable.ic_menu_send,
        context.getString(R.string.notif_carrier_reply),
        replyPending,
    ).addRemoteInput(
        android.app.RemoteInput.Builder(CARRIER_REPLY_INPUT_KEY)
            .setLabel(context.getString(R.string.messages_input_hint))
            .build(),
    ).build()

    val notification = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(displayName?.takeIf { it.isNotBlank() } ?: sender)
        .setContentText(body.take(120))
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .addAction(replyAction)
        .build()
    manager.notify(threadKey, notifId, notification)
    return true
}

/**
 * Inline notification reply (proof flavor): sends on the thread's bound
 * SIM via the carrier history support send path, then cancels the
 * notification. Category-only logging; the reply text is never logged.
 */
class CarrierSmsReplyReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val results = android.app.RemoteInput.getResultsFromIntent(intent)
        val text = results?.getCharSequence(CARRIER_REPLY_INPUT_KEY)
            ?.toString()?.takeIf { it.isNotBlank() } ?: return
        val subscriptionId = intent.getIntExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, -1)
        val address = intent.getStringExtra(EXTRA_CARRIER_ADDRESS).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_CARRIER_NOTIF_ID, 0)
        val threadKey = intent.getStringExtra(
            org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD,
        )
        if (subscriptionId < 0 || address.isBlank()) return
        Thread {
            val result = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                .send(context, subscriptionId, address, text)
            smsRoleLogger.logSafely(
                "CARRIER_REPLY category=" +
                    result?.javaClass?.simpleName?.lowercase(),
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            if (threadKey == null || manager == null) return@Thread
            // The system keeps a notification that was replied to until the app
            // updates it, so a plain cancel leaves it in the shade. Update it:
            // sent = goes away by itself, failed = stays and says so.
            val sent = result is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched
            val open = android.app.PendingIntent.getActivity(
                context, notifId,
                android.content.Intent(context, org.evensteven.phone.ui.MainActivity::class.java).apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(
                threadKey, notifId,
                Notification.Builder(context, "sms_carrier")
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(address)
                    .setContentText(if (sent) text else context.getString(R.string.notif_carrier_not_sent, text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .apply { if (sent) setTimeoutAfter(1_000) }
                    .build(),
            )
        }.start()
    }
}
