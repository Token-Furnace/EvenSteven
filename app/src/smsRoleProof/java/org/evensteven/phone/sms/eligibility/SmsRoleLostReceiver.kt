package org.evensteven.phone.sms.eligibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import org.evensteven.phone.R
import org.evensteven.phone.ui.MainActivity

/**
 * Tells the user when EvenSteven stops being the default SMS app.
 *
 * ACTION_DEFAULT_SMS_PACKAGE_CHANGED is delivered by the platform to both the
 * old and the new default app (extra EXTRA_IS_DEFAULT_SMS_APP). When the role is
 * lost we post one quiet notification that opens the app; when the role comes
 * back we remove it. The app's own stored texts keep their honest state; this
 * only informs the user.
 */
class SmsRoleLostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED) return
        val isDefault = intent.getBooleanExtra(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP, false)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (isDefault) {
            manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID)
            return
        }
        val channel = CHANNEL_ID
        manager.createNotificationChannel(
            NotificationChannel(channel, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_LOW),
        )
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notif_sms_role_lost))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.notif_sms_role_lost)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify(NOTIFICATION_TAG, NOTIFICATION_ID, notification)
    }

    internal companion object {
        /**
         * Own channel. Creating "sms_carrier" with a lower importance would
         * lower it for good, and later texts would arrive without a sound.
         */
        const val CHANNEL_ID = "sms_role"
        const val NOTIFICATION_TAG = "sms_role_lost"
        const val NOTIFICATION_ID = 41041
    }
}
