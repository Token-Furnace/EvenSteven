package org.evensteven.phone.spamlist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.telecom.TelecomManager
import org.evensteven.phone.R

private const val CHANNEL = "spam_warning"
private const val NOTIFICATION_ID = 958

/**
 * The default dialer shows the warning on its call screen. With only the call
 * screening role that screen is another app's, so the warning is a notification.
 */
internal fun notifySpamWarning(context: Context, number: String, lines: Collection<String>, region: String?) {
    val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
    if (dialer == context.packageName) return
    val list = spamWarning(context, number, lines, region) ?: return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL, context.getString(R.string.channel_spam_warnings), NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            // The dialer is already ringing.
            setSound(null, null)
        }
    )
    val notification = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle(number)
        .setContentText(context.getString(R.string.spam_warning, list))
        .setAutoCancel(true)
    context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        notification.setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, it, PendingIntent.FLAG_IMMUTABLE))
    }
    manager.notify(number, NOTIFICATION_ID, notification.build())
}
