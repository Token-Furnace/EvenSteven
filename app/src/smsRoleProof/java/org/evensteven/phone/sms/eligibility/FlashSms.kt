package org.evensteven.phone.sms.eligibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import org.evensteven.phone.R
import org.evensteven.phone.ui.MainActivity

/**
 * Flash SMS (message class 0) handling.
 *
 * 3GPP TS 23.038 section 4 (SMS Data Coding Scheme): "When a mobile terminated
 * message is class 0 and the MS has the capability of displaying short messages,
 * the MS shall display the message immediately and send an acknowledgement to the
 * SC when the message has successfully reached the MS irrespective of whether
 * there is memory available in the (U)SIM or ME. The message shall not be
 * automatically stored in the (U)SIM or ME."
 *
 * Smallest honest solution: show the full text as an alert notification and do
 * not insert it in the provider. If classification is unclear, the normal path
 * stores and alerts as today (losing a text is worse).
 */
internal object FlashSms {
    private const val CHANNEL_ID = "sms_carrier"
    private const val NOTIFICATION_ID = 41042

    /** True only when every decoded PDU is clearly class 0. */
    fun isFlash(intent: Intent): Boolean = runCatching {
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return false
        if (messages.isEmpty()) return false
        messages.all { it.messageClass == SmsMessage.MessageClass.CLASS_0 }
    }.getOrDefault(false)

    /** Show the flash text at once; full text, never logged. */
    fun show(context: Context, intent: Intent): Boolean = runCatching {
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return false
        if (messages.isEmpty()) return false
        val sender = messages.firstOrNull()?.originatingAddress?.takeIf { it.isNotBlank() } ?: ""
        val body = messages.mapNotNull { it.displayMessageBody ?: it.messageBody }.joinToString("")
        if (body.isBlank() && sender.isBlank()) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
        )
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (sender.isNotBlank()) sender else context.getString(R.string.app_name)
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body.take(120))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        // Not stored anywhere, so a second flash text must not replace the first.
        manager.notify("flash:" + System.nanoTime(), NOTIFICATION_ID, notification)
        true
    }.getOrDefault(false)
}
