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
 * Pure role-change decision for [SmsRoleLostReceiver], reachable from a
 * plain JVM unit test (no Robolectric in this repo).
 */
internal object SmsRoleLostLogic {
    enum class Action {
        /** Role lost and another app now holds it: "arrive in the other app" is true. */
        POST_WITH_SUCCESSOR,

        /** Role lost with no successor: say plainly that SIM texts are not shown. */
        POST_NO_SUCCESSOR,

        /** Role (back) held: remove the notice. */
        CANCEL,

        /** Not a default-SMS-package change. */
        IGNORE,
    }

    fun decide(action: String?, isDefault: Boolean, successorPackage: String?): Action = when {
        action != Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED -> Action.IGNORE
        isDefault -> Action.CANCEL
        successorPackage.isNullOrBlank() -> Action.POST_NO_SUCCESSOR
        else -> Action.POST_WITH_SUCCESSOR
    }
}

/**
 * Tells the user when EvenSteven stops being the default SMS app.
 *
 * ACTION_DEFAULT_SMS_PACKAGE_CHANGED is delivered by the platform to both the
 * old and the new default app (extra EXTRA_IS_DEFAULT_SMS_APP, and
 * EXTRA_PACKAGE_NAME naming the successor when there is one). When the role
 * is lost we post one quiet notification that opens the app; when the role
 * comes back we remove it. The app's own stored texts keep their honest state;
 * this only informs the user. A failing notice never crashes the receiver.
 * Complements main's in-app role-lost banner: that shows only when the app
 * is opened; this shade notice also reaches the user when it is not.
 */
class SmsRoleLostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isDefault = intent.getBooleanExtra(Telephony.Sms.Intents.EXTRA_IS_DEFAULT_SMS_APP, false)
        val successor = runCatching {
            intent.getStringExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME)
        }.getOrNull()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        when (SmsRoleLostLogic.decide(intent.action, isDefault, successor)) {
            SmsRoleLostLogic.Action.IGNORE -> return
            SmsRoleLostLogic.Action.CANCEL -> {
                runCatching { manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID) }
                return
            }
            SmsRoleLostLogic.Action.POST_WITH_SUCCESSOR -> post(context, manager, successorText = true)
            SmsRoleLostLogic.Action.POST_NO_SUCCESSOR -> post(context, manager, successorText = false)
        }
    }

    private fun post(context: Context, manager: NotificationManager, successorText: Boolean) {
        runCatching {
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
            // With a successor the coordinator wording is true. Without one,
            // "arrive in the other app" would be false, so reuse main's
            // in-app banner strings, which are true either way.
            val title = if (successorText) context.getString(R.string.app_name)
                else context.getString(R.string.sms_role_lost_notice_title)
            val body = if (successorText) context.getString(R.string.notif_sms_role_lost)
                else context.getString(R.string.sms_role_lost_notice_body)
            val notification = Notification.Builder(context, channel)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOngoing(false)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
            manager.notify(NOTIFICATION_TAG, NOTIFICATION_ID, notification)
        }.onFailure {
            smsRoleLogger("SMS_ROLE_LOST_NOTICE category=post_failed error=${it.javaClass.simpleName}")
        }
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
