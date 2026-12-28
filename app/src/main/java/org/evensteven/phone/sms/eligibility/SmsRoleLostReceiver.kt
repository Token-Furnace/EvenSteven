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
 * plain JVM unit test (no Robolectric in this repo). One wording for both
 * cases (Shri, via coordinator): whether or not another app now holds the
 * role, the notice only claims that new SIM texts will not show here.
 */
internal object SmsRoleLostLogic {
    enum class Action {
        /** Role lost: post the one role-lost notice. */
        POST,

        /** Role (back) held: remove the notice. */
        CANCEL,

        /** Not a default-SMS-package change. */
        IGNORE,
    }

    fun decide(action: String?, roleHeldFresh: Boolean): Action = when {
        action != Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED -> Action.IGNORE
        roleHeldFresh -> Action.CANCEL
        else -> Action.POST
    }
}

/**
 * Tells the user when EvenSteven stops being the default SMS app.
 *
 * ACTION_DEFAULT_SMS_PACKAGE_CHANGED is delivered by the platform to both the
 * old and the new default app (extra EXTRA_IS_DEFAULT_SMS_APP). When the role
 * is lost we post one quiet notification that opens the app; when the role
 * comes back we remove it. The app's own stored texts keep their honest state;
 * this only informs the user. A failing notice never crashes the receiver.
 * Complements main's in-app role-lost banner: that shows only when the app
 * is opened; this shade notice also reaches the user when it is not.
 */
class SmsRoleLostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Never trust the intent extra alone: re-verify the actual role fresh
        // (repo precedent DefaultDialerHelper), so a spoofed broadcast cannot
        // post a false role-lost notice or cancel the genuine one.
        val roleHeldFresh = runCatching {
            org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld()
        }.getOrDefault(false)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        when (SmsRoleLostLogic.decide(intent.action, roleHeldFresh)) {
            SmsRoleLostLogic.Action.IGNORE -> return
            SmsRoleLostLogic.Action.CANCEL -> {
                runCatching { manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID) }
                // #1513: Android's message store takes our writes again, so finish what is waiting now.
                val app = context.applicationContext
                val pending = goAsync()
                kotlin.concurrent.thread(name = "sms-role-back") {
                    try {
                        runCatching { retryFailedProviderInserts(app) }
                        runCatching { MmsLive.finishKept(app) }
                    } finally {
                        pending?.finish()
                    }
                }
                return
            }
            SmsRoleLostLogic.Action.POST -> post(context, manager)
        }
    }

    private fun post(context: Context, manager: NotificationManager) {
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
            val title = context.getString(R.string.notif_sms_role_lost_title)
            val body = context.getString(R.string.notif_sms_role_lost)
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
