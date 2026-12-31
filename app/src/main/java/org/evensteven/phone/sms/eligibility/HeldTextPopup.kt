package org.evensteven.phone.sms.eligibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.text.format.DateUtils
import org.evensteven.phone.R
import org.evensteven.phone.messaging.TextNoticeNames
import org.evensteven.phone.sms.activeTextSubscriptions
import org.evensteven.phone.ui.HeldTextLive
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.phone.ui.heldTextIntent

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
                ).apply { enableVibration(true) },
            )
        }
    }

    /**
     * Shows or replaces a held-text notice for one row; each row opens independently.
     * An open app gets the popup by itself, also when the notice cannot be posted.
     */
    fun show(
        context: Context,
        sender: String,
        body: String,
        reason: String,
        heldId: Long,
        receivedAt: Long,
        homeCountry: String? = null,
        subscriptionId: Int = -1,
        deliveryKey: String = "",
    ): Boolean = runCatching {
        val small = friendlyReason(reason).orEmpty()
        val trace = heldTextDetails(
            timeLabel = context.getString(R.string.recents_call_card_time),
            time = DateUtils.formatDateTime(
                context, receivedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
            ),
            simLabel = context.getString(R.string.sim_badge),
            sim = simName(context, subscriptionId),
            reason = safeErrorDetail(reason),
        )
        // One delivery, one popup and one notice: under its row once it has one.
        val rowId = HeldTextLive.add(HeldTextRow(sender, body, small, trace, heldId, deliveryKey))
        if (rowId > 0 && deliveryKey.isNotEmpty()) clear(context, unqueuedHeldId(deliveryKey))
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val tag = "sms_held:" + rowId
        val requestCode = tag.hashCode()
        val open = PendingIntent.getActivity(
            context,
            requestCode,
            heldTextIntent(context, rowId).apply {
                putExtra(HeldTextRow.EXTRA_SENDER, sender)
                putExtra(HeldTextRow.EXTRA_BODY, body)
                putExtra(HeldTextRow.EXTRA_REASON, small)
                putExtra(HeldTextRow.EXTRA_TRACE, trace)
                putExtra(HeldTextRow.EXTRA_ROW_ID, rowId)
                putExtra(HeldTextRow.EXTRA_KEY, deliveryKey)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val bodyPreview = body.take(120)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.held_text_notif_title))
            .setContentText(sender + ": " + bodyPreview)
            .setStyle(Notification.BigTextStyle().bigText(sender + ": " + body))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            // Each notice is its own group, so Android never bundles them into one
            // collapsed group whose tap opens the oldest text instead of the tapped one.
            .setGroup(tag)
        manager.notify(tag, requestCode, builder.build())
        TextNoticeNames.update(context, tag, requestCode, listOf(sender), homeCountry) { contactOf ->
            val displaySender = contactOf(sender) ?: sender
            builder
                .setContentText(displaySender + ": " + bodyPreview)
                .setStyle(Notification.BigTextStyle().bigText(displaySender + ": " + body))
                .build()
        }
        true
    }.getOrDefault(false)

    /** The SIM's slot; null when Android does not tell. */
    private fun simName(context: Context, subscriptionId: Int): String? =
        activeTextSubscriptions(context)?.firstOrNull { it.subscriptionId == subscriptionId }
            ?.let { simSlotName(it.slotIndex) }

    /** Clears the held-text notification for one row once the popup has been acted on. */
    fun clear(context: Context, rowId: Long) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tag = "sms_held:" + rowId
        manager.cancel(tag, tag.hashCode())
    }
}
