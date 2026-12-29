package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import org.evensteven.phone.R
import org.evensteven.phone.messaging.TextNoticeNames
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
 * stores and alerts as today (losing a text is worse). The show/store decision
 * itself is [FlashSmsLogic], a pure function a plain unit test reaches; this
 * object is only the Android glue around it.
 */
internal object FlashSms {
    private const val CHANNEL_ID = "sms_carrier"
    private const val NOTIFICATION_ID = 41042

    /** True only when every decoded PDU is clearly class 0. */
    fun isFlash(intent: Intent): Boolean = FlashSmsLogic.isFlash(classesOf(intent))

    private fun classesOf(intent: Intent): List<String?> = runCatching {
        Telephony.Sms.Intents.getMessagesFromIntent(intent)
            ?.map { runCatching { it.messageClass?.name }.getOrNull() }
            .orEmpty()
    }.getOrDefault(emptyList())

    /**
     * Show the flash text at once; full text, never logged. Returns false —
     * so the caller keeps the text through the normal store-and-alert path —
     * when it is not flash, when there is nothing to show, or when showing
     * is not possible (no permission, notifications off, channel blocked).
     * A throwing notification path also returns false: a notice failure must
     * never lose the text.
     */
    fun show(context: Context, intent: Intent): Boolean = runCatching {
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return false
        if (messages.isEmpty()) return false
        val sender = FlashSmsLogic.senderOf(messages.map { it.originatingAddress })
        val body = FlashSmsLogic.bodyOf(messages.map { it.displayMessageBody ?: it.messageBody })
        val classes = messages.map { runCatching { it.messageClass?.name }.getOrNull() }
        showDecoded(context, sender, body, classes)
    }.getOrDefault(false)

    /**
     * Show an already-classified flash text (the delivery path, after
     * screening, with the assembled body). [title] is the sender display
     * name or number. Same false-means-keep-it contract as [show].
     */
    fun showText(context: Context, title: String, body: String): Boolean = runCatching {
        showDecoded(context, title, body, listOf("CLASS_0"))
    }.getOrDefault(false)

    private fun showDecoded(context: Context, sender: String, body: String, classes: List<String?>): Boolean {
        if (!FlashSmsLogic.isShowable(sender, body)) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val canShow = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        if (FlashSmsLogic.decide(classes, canShow) !=
            FlashSmsLogic.Decision.SHOW_AND_DO_NOT_STORE
        ) return false
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (sender.isNotBlank()) sender else context.getString(R.string.app_name)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body.take(120))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            // The notice is the only copy of this text: tapping it open or
            // swiping in the shade must not destroy it (same standard as the
            // unsaved-text notice).
            .setAutoCancel(false)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        // Not stored anywhere, so a second flash text must not replace the first.
        val tag = "flash:" + System.nanoTime()
        manager.notify(tag, NOTIFICATION_ID, builder.build())
        TextNoticeNames.update(context, tag, NOTIFICATION_ID, listOf(sender)) { contactOf ->
            builder.setContentTitle(contactOf(sender) ?: title).setOnlyAlertOnce(true).build()
        }
        return true
    }
}
