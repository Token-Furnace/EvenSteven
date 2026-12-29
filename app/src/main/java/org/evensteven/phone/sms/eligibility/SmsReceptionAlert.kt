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
import org.evensteven.phone.ui.heldTextIntent

/**
 * Rejected-text notices (Shri-approved wording): 2-4 always a notification,
 * tap opens the popup; expandable (BigTextStyle); a code line only when
 * Android returned one and the actual one; duplicate (result 5) stays quiet
 * upstream; SIM_FULL carries no code line. No sender/text in reject notices.
 */
internal object SmsReceptionAlert {
    private const val CHANNEL_ID = "sms_carrier"
    private const val NOTIFICATION_ID = 41043

    /** The tap takes the notice away, so the popup carries its words. A row id of its own keeps two notices apart. */
    private fun openPending(context: Context, notice: String, moreInfo: String, rowId: Long): PendingIntent =
        PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            heldTextIntent(context, rowId)
                .putExtra(HeldTextRow.EXTRA_REASON, notice)
                .putExtra(HeldTextRow.EXTRA_TRACE, moreInfo)
                .putExtra(HeldTextRow.EXTRA_ROW_ID, rowId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** result 3 storage full wording; small line 'Android code 3'. */
    fun notifyStorageFull(context: Context) {
        notify(context, R.string.notif_sms_storage_full, R.string.notif_android_code to 3, moreInfoStorageFull())
    }

    /** no usable reason (e.g. result 2): 'No reason given', small 'Android code 2'. */
    fun notifyNoReason(context: Context, code: Int) {
        notify(context, R.string.notif_sms_receive_failed, R.string.notif_android_code to code, moreInfoGeneral(code))
    }

    /** rejected broadcast without any result extra: no code line. */
    fun notifyNoReasonNoCode(context: Context) {
        notify(context, R.string.notif_sms_receive_failed, null, moreInfoNoCode())
    }

    /** SIM_FULL: no code line, More info shows time. */
    fun notifySimFull(context: Context) {
        notify(context, R.string.sim_full_notice, null, moreInfoSimFull())
    }

    private fun notify(context: Context, mainRes: Int, codePair: Pair<Int, Int>?, moreInfo: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
        )
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val main = context.getString(mainRes)
        val small = codePair?.let { context.getString(it.first, it.second) }
        val text = listOfNotNull(main, small).joinToString("\n")
        val open = openPending(context, text, moreInfo, rowId = -2L - System.nanoTime().and(Long.MAX_VALUE shr 1))
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(main.take(120))
            .setStyle(Notification.BigTextStyle().bigText(text + "\n" + moreInfo))
            .setContentIntent(open)
            .addAction(android.R.drawable.stat_notify_chat, context.getString(R.string.notif_more_info), open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify("sms_rejected:" + System.nanoTime(), NOTIFICATION_ID, notification)
    }

    private fun moreInfoStorageFull(): String =
        java.text.SimpleDateFormat.getDateTimeInstance().format(java.util.Date()) + " Android had no room to store it"

    private fun moreInfoGeneral(code: Int): String =
        java.text.SimpleDateFormat.getDateTimeInstance().format(java.util.Date()) + " general error, no cause given (code " + code + ")"

    private fun moreInfoSimFull(): String =
        java.text.SimpleDateFormat.getDateTimeInstance().format(java.util.Date())

    private fun moreInfoNoCode(): String =
        java.text.SimpleDateFormat.getDateTimeInstance().format(java.util.Date()) + " Android gave no code"
}
