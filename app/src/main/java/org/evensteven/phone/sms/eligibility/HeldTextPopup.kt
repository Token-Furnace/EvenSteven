package org.evensteven.phone.sms.eligibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.evensteven.phone.R
import org.evensteven.phone.messaging.TextNoticeNames
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.phone.ui.MainActivity

/**
 * Heads-up notice for held texts when the app is closed (owner spec): sender
 * and text visible, tap opens the app's held-text dialog, kept until Close.
 * No full-screen intent (Play policy). Trace/reason rides the CrashCapture-
 * shaped record so ReportProblemDialog's includeCrash carries it to the
 * report; never text or numbers in the trace fields.
 */
internal object HeldTextPopup {
    const val CHANNEL_ID = "sms_held"
    private const val NOTIFICATION_ID = 41044

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.tab_messages),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    enableVibration(true)
                },
            )
        }
    }

    fun show(context: Context, sender: String, body: String, reason: String, rowId: Long = -1L): Boolean = runCatching {
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_HELD_TEXT, true)
                putExtra(HeldTextRow.EXTRA_SENDER, sender)
                putExtra(HeldTextRow.EXTRA_BODY, body)
                putExtra(HeldTextRow.EXTRA_REASON, reason)
                putExtra(HeldTextRow.EXTRA_TRACE, reason)
                putExtra(HeldTextRow.EXTRA_ROW_ID, rowId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(sender)
            .setContentText(body.take(120))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_MESSAGE)
        val tag = "sms_held:" + System.nanoTime()
        manager.notify(tag, NOTIFICATION_ID, builder.build())
        TextNoticeNames.update(context, tag, NOTIFICATION_ID, listOf(sender)) { contactOf ->
            builder.setContentTitle(contactOf(sender) ?: sender).setOnlyAlertOnce(true).build()
        }
        true
    }.getOrDefault(false)
}
