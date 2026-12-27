package org.evensteven.phone.sms.eligibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.evensteven.phone.R
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.phone.ui.MainActivity

/**
 * Heads-up notice for held texts when the app is closed (owner spec SHRI27 update 2):
 * Notification shows "This message is not saved", then sender and text;
 * tap opens the app's held-text dialog, kept until Discard.
 * No full-screen intent (Play policy). Trace/reason rides the CrashCapture-
 * shaped record so ReportProblemDialog's includeCrash carries it to the
 * report; never text or numbers in the trace fields.
 */
internal object HeldTextPopup {
    const val CHANNEL_ID = "sms_held"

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

    /**
     * Shows (or replaces) a held-text notification for one message.
     * Each notification opens its own message via [org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_HELD_TEXT].
     */
    fun show(context: Context, sender: String, body: String, reason: String, rowId: Long): Boolean = runCatching {
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        // Unique per-row requestCode so FLAG_UPDATE_CURRENT does not replace
        // a different row's notification. Uses rowId.hashCode() following the
        // baseTag.hashCode() pattern from postCarrierStorageFailureAlert.
        val requestCode = ("sms_held:" + rowId).hashCode()
        val open = PendingIntent.getActivity(
            context,
            requestCode,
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
        // Warning title per Shri spec; body = sender + first line of text.
        val bodyPreview = body.take(120)
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(stringResource(context, R.string.held_text_notif_title))
            .setContentText(sender + ": " + bodyPreview)
            .setStyle(Notification.BigTextStyle().bigText(sender + ": " + body))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        manager.notify("sms_held:" + rowId, requestCode, notification)
        true
    }.getOrDefault(false)

    /** Clears the held-text notification for one row once the popup has been acted on. */
    fun clear(context: Context, rowId: Long) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel("sms_held:" + rowId, ("sms_held:" + rowId).hashCode())
    }
}
