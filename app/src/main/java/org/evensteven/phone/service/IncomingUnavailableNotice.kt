package org.evensteven.phone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.R
import org.evensteven.phone.ui.MainActivity

/**
 * Tells the user that incoming internet calls cannot be received because the
 * registration foreground service is not running. Tapping opens the app,
 * which starts the service again.
 */
object IncomingUnavailableNotice {

    enum class Reason(val textRes: Int) {
        START_BLOCKED(R.string.notif_incoming_off_start_blocked),
        TIME_LIMIT(R.string.notif_incoming_off_time_limit)
    }

    private const val TAG = "IncomingUnavailable"
    private const val CHANNEL = "evensteven_incoming_unavailable"
    private const val NOTIFICATION_ID = 1005

    fun show(context: Context, reason: Reason) {
        Log.w(TAG, "incoming_unavailable reason=$reason")
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    context.getString(R.string.channel_incoming_unavailable),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
            val open = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = context.getString(reason.textRes)
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.notif_incoming_off_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    fun clear(context: Context) {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        }
    }
}
