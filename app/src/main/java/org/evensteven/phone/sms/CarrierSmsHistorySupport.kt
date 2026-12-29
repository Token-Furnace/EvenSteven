package org.evensteven.phone.sms

import android.content.Context
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.smsprovider.InboundMmsRecord
import java.util.ServiceLoader

/**
 * Main-source seam for carrier-SMS history in the Messages screen
 * (issue #42 overnight §1-B). Mirrors [SmsRoleSupport]: the real
 * implementation is part of the normal app behind this interface and
 * is discovered via [ServiceLoader]; without it every entry point
 * answers empty/false, so the Messages surface stays SIP-only.
 *
 * Implementations must fail closed: without the SMS role held, reads
 * return empty and sends are refused — never a partial or
 * wrong-subscription result.
 */
interface CarrierSmsHistorySupport {

    /** Carrier conversations from the system provider, newest first. */
    fun conversations(context: Context): List<VoipConversation>

    /**
     * #1509 thread-list-first: latest SMS rows per thread only, no per-picture
     * queries, so the thread list renders before the full read settles.
     * Default empty; [conversations] still owns the complete result.
     */
    fun quickConversations(context: Context): List<VoipConversation> = emptyList()

    /** Messages of one carrier thread (`carrier:<subId>|<digits>`), ascending. */
    fun messages(context: Context, threadKey: String): List<VoipMessage>

    /**
     * Blocked-folder messages (issue #448), oldest first, all under
     * threadKey `carrier:blocked`. Empty when no impl/role/store rows.
     */
    fun blockedMessages(context: Context): List<VoipMessage> = emptyList()

    /** Mark a carrier thread's inbox rows read in the provider. */
    fun markRead(context: Context, threadKey: String): Boolean

    /**
     * Permanently delete one carrier thread (or the blocked folder) from
     * Android's SMS and MMS store, with the app's private copies. True only
     * when all of it is gone. Blocking: off the main thread only.
     */
    fun deleteThread(context: Context, threadKey: String): Boolean = false

    /** True when Android lets this app delete SIM texts (it is the default texting app). */
    fun canDelete(context: Context): Boolean = false

    /** Messages [deleteThread] would remove, null when they cannot be counted. Blocking. */
    fun threadSize(context: Context, threadKey: String): Int? = null

    /** [deleteThread] for one message id of a carrier thread or the blocked folder. */
    fun deleteMessage(context: Context, messageId: String): Boolean = false

    /**
     * Send one carrier SMS on the thread's bound subscription.
     * Implementations may block (sent-report latch); callers must
     * invoke off the main thread. [address] is the thread's remote
     * address as stored in the provider.
     */
    fun send(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
    ): VoipMessageSendResult

    /**
     * Remove one FAILED outgoing row before its text is sent again. True only
     * for the caller that removed it, so a double press cannot send twice.
     */
    fun takeFailed(context: Context, messageId: String): Boolean = false

    /**
     * Observe provider changes so new texts appear without reopening
     * the Messages screen. Returns a handle whose close() unregisters;
     * null when observation is unavailable (release build).
     */
    /**
     * Send one picture, with optional text, on the thread's SIM. Off-main-thread only.
     * The outcome names the cause: a closed SMS-role gate is
     * [VoipMessageSendResult.Failed] with reason `sms_role_not_held` (#1153),
     * never a bare false that the caller can only report generically.
     */
    fun sendPicture(context: Context, subscriptionId: Int, address: String, picture: android.net.Uri, text: String): VoipMessageSendResult =
        VoipMessageSendResult.Failed("picture_not_sent")

    /**
     * Retry a pending picture download (row kept after a failed fetch;
     * [messageId] is the `mms:<row>:pending` id shown in the thread).
     * Off-main-thread only.
     */
    fun retryPictureDownload(context: Context, messageId: String): Boolean = false

    /**
     * Send one FAILED picture or group message (`mms:<row>:...`) again, from its
     * stored parts and in the same row. Not dispatched when it may already have
     * gone out (not confirmed) or could not be started; a closed SMS-role gate
     * is [VoipMessageSendResult.Failed] with reason `sms_role_not_held`
     * (#1153), never a bare false. Off-main-thread only.
     */
    fun retryPictureSend(context: Context, messageId: String): VoipMessageSendResult =
        VoipMessageSendResult.Failed("picture_not_sent")

    /** [onHeldTextsChecked] runs, on any thread, when the check for texts that were not saved has ended, whatever it found. */
    fun startObserving(context: Context, onHeldTextsChecked: () -> Unit, onChange: () -> Unit): AutoCloseable? {
        onHeldTextsChecked()
        return null
    }

    /**
     * Inbound MMS records of one `mms:` thread key, in registration order.
     * Content reaches the Messages surface only through this seam; the
     * impl owns the registry read and must fail closed (empty when the SMS
     * role is not held).
     */
    fun mmsThreadRecords(context: Context, threadKey: String): List<InboundMmsRecord> = emptyList()

    /** Whether the SMS role is held right now (fail-closed gate read). */
    fun mmsAccessHeld(context: Context): Boolean = false

    /**
     * Blocking download attempt for one registered record
     * (subscription + transaction id). OFF-MAIN only: the call returns only
     * once the attempt settled (READY / FAILED / UNAVAILABLE). True when the
     * record ended READY; the impl gate-checks first and refuses when the
     * role is not held.
     */
    fun mmsDownload(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean = false

    /**
     * Blocking cancel of a pending/in-flight attempt. OFF-MAIN only;
     * gate-checked in the impl (refused when the role is not held).
     */
    fun mmsCancel(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean = false

    /**
     * Release one record's temp storage after dismiss/role-loss. Must NOT be
     * gate-checked: the RoleLost release has to work after the role was lost,
     * so a closed gate must not turn this into a no-op. Exactly-once per
     * record is the impl's (controller's) promise.
     */
    fun mmsReleaseTemp(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean = false

    /**
     * Registry/content version: bumped whenever the impl's MMS state changed
     * (delivery registered, download settled, release performed). Callers use
     * it as a refresh key; zero when no impl answers.
     */
    fun mmsVersion(): Int = 0
}

/** ServiceLoader-backed holder; empty answers when no impl is present. */
object CarrierSmsHistoryHolder {

    private val impl: CarrierSmsHistorySupport? by lazy {
        runCatching {
            ServiceLoader.load(CarrierSmsHistorySupport::class.java).firstOrNull()
        }.getOrNull()
    }

    fun available(): Boolean = impl != null

    fun conversations(context: Context): List<VoipConversation> =
        impl?.conversations(context).orEmpty()

    fun quickConversations(context: Context): List<VoipConversation> =
        impl?.quickConversations(context).orEmpty()

    fun messages(context: Context, threadKey: String): List<VoipMessage> =
        impl?.messages(context, threadKey).orEmpty()

    fun blockedMessages(context: Context): List<VoipMessage> =
        impl?.blockedMessages(context).orEmpty()

    fun markRead(context: Context, threadKey: String): Boolean =
        impl?.markRead(context, threadKey) ?: false

    fun deleteThread(context: Context, threadKey: String): Boolean =
        impl?.deleteThread(context, threadKey) ?: false

    fun canDelete(context: Context): Boolean = impl?.canDelete(context) ?: false

    fun threadSize(context: Context, threadKey: String): Int? = impl?.threadSize(context, threadKey)

    fun deleteMessage(context: Context, messageId: String): Boolean =
        impl?.deleteMessage(context, messageId) ?: false

    fun send(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
    ): VoipMessageSendResult? = impl?.send(context, subscriptionId, address, body)

    fun takeFailed(context: Context, messageId: String): Boolean =
        impl?.takeFailed(context, messageId) ?: false

    fun sendPicture(context: Context, subscriptionId: Int, address: String, picture: android.net.Uri, text: String): VoipMessageSendResult =
        impl?.sendPicture(context, subscriptionId, address, picture, text)
            ?: VoipMessageSendResult.Failed("picture_not_sent")

    fun retryPictureSend(context: Context, messageId: String): VoipMessageSendResult =
        impl?.retryPictureSend(context, messageId)
            ?: VoipMessageSendResult.Failed("picture_not_sent")

    fun retryPictureDownload(context: Context, messageId: String): Boolean =
        impl?.retryPictureDownload(context, messageId) ?: false

    fun startObserving(context: Context, onHeldTextsChecked: () -> Unit, onChange: () -> Unit): AutoCloseable? {
        val support = impl
        if (support == null) onHeldTextsChecked() // no SIM texts in this build, so none can be waiting
        return support?.startObserving(context, onHeldTextsChecked, onChange)
    }

    fun mmsThreadRecords(context: Context, threadKey: String): List<InboundMmsRecord> =
        impl?.mmsThreadRecords(context, threadKey).orEmpty()

    fun mmsAccessHeld(context: Context): Boolean = impl?.mmsAccessHeld(context) ?: false

    fun mmsDownload(context: Context, subscriptionId: Int, transactionId: String): Boolean =
        impl?.mmsDownload(context, subscriptionId, transactionId) ?: false

    fun mmsCancel(context: Context, subscriptionId: Int, transactionId: String): Boolean =
        impl?.mmsCancel(context, subscriptionId, transactionId) ?: false

    fun mmsReleaseTemp(context: Context, subscriptionId: Int, transactionId: String): Boolean =
        impl?.mmsReleaseTemp(context, subscriptionId, transactionId) ?: false

    fun mmsVersion(): Int = impl?.mmsVersion() ?: 0
}
