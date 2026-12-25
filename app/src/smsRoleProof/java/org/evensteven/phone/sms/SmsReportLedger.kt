package org.evensteven.phone.sms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsMessage
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.sms.eligibility.postCarrierSendResult
import org.evensteven.phone.sms.eligibility.smsRoleLogger
import org.evensteven.smsprovider.OutgoingSmsDispatch
import org.evensteven.smsprovider.OutgoingSmsMessageRollup
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.OutgoingSmsPartState
import org.evensteven.smsprovider.OutgoingSmsSnapshotCodec
import org.evensteven.smsprovider.OutgoingSmsState
import org.evensteven.smsprovider.SmsSendResult

/** Failure reason of a send without any answer from the radio: it may have gone out. */
internal const val CARRIER_SEND_UNKNOWN = "carrier_send_has_unknown"

/** The text may have gone out. The flag decides, never the wording of the reason. */
internal fun VoipMessageSendResult?.isUnconfirmedSend(): Boolean =
    this is VoipMessageSendResult.Failed && mayHaveLeft

/** What one status report says about one part. */
enum class DeliveryVerdict { DELIVERED, NOT_DELIVERED, NO_VERDICT }

/**
 * Meaning of the status inside a delivery report (issue #41).
 *
 * Android sends the delivery broadcast with RESULT_OK for EVERY status
 * report; the real answer is the TP-Status octet of the attached PDU.
 * 3GPP TS 23.040 section 9.2.3.15:
 *  - 0x00 "Short message received by the SME": delivered.
 *  - 0x01 "forwarded by the SC to the SME but the SC is unable to confirm
 *    delivery", 0x02 "replaced by the SC": no proof of delivery.
 *  - 0x20..0x3F "Temporary error, SC still trying to transfer SM": wait.
 *  - 0x40..0x7F permanent error, or temporary error and the "SC is not making
 *    any more transfer attempts": not delivered.
 * 3GPP2 C.S0015 section 4.5.21 (Message Status), as SmsMessage.getStatus()
 * returns it: error class in bits 24-25 (3 = permanent), status code in bits
 * 16-23 (2 = delivered).
 * No status, or one we cannot read, proves nothing.
 */
fun deliveryVerdict(format: String?, status: Int?): DeliveryVerdict = when {
    status == null -> DeliveryVerdict.NO_VERDICT
    format == "3gpp2" -> when {
        (status shr 24) and 0x03 == 3 -> DeliveryVerdict.NOT_DELIVERED
        (status shr 24) and 0x03 == 0 && (status shr 16) and 0xFF == 2 -> DeliveryVerdict.DELIVERED
        else -> DeliveryVerdict.NO_VERDICT
    }
    status == 0x00 -> DeliveryVerdict.DELIVERED
    status in 0x40..0x7F -> DeliveryVerdict.NOT_DELIVERED
    else -> DeliveryVerdict.NO_VERDICT
}

/** Reads the verdict of one delivery broadcast; never logs the PDU. */
internal fun deliveryVerdictOf(intent: Intent, resultCode: Int): DeliveryVerdict {
    val format = intent.getStringExtra("format")
    val status = runCatching {
        intent.getByteArrayExtra("pdu")?.let { SmsMessage.createFromPdu(it, format) }
            ?.takeIf { it.isStatusReportMessage }?.status
    }.getOrNull()
    // AOSP always sends RESULT_OK here (SmsDispatchersController.triggerDeliveryIntent);
    // a vendor code other than OK without a readable report is a failure.
    if (status == null && resultCode != Activity.RESULT_OK) return DeliveryVerdict.NOT_DELIVERED
    return deliveryVerdict(format, status)
}

enum class PartReport { SENT, REFUSED, DELIVERED, NOT_DELIVERED }

/** What the stored text row may honestly say. */
enum class TextRowState { SENT, DELIVERED, FAILED, UNCONFIRMED }

/** Where the ledger text lives; survives the process in the app, a map in tests. */
interface SmsReportStore {
    fun rows(): Set<Long>
    fun read(row: Long): String?
    fun write(row: Long, text: String?)
}

/**
 * Durable per-part record of texts handed to the radio, keyed by provider row
 * (issue #41). A report can arrive minutes or days later, after the sender
 * object, or the whole process, is gone. Transitions are those of
 * [OutgoingSmsDispatch]; nothing here ever sends. Parts start UNKNOWN: handed
 * over, no answer yet. Message text and number are never stored. Only the
 * newest [maxRows] texts are kept.
 */
class SmsReportLedger(private val store: SmsReportStore, private val maxRows: Int = 500) {
    fun open(row: Long, subscriptionId: Int, messageId: String, parts: Int) {
        val bound = (0 until parts).map { OutgoingSmsPartId(messageId, it) }.associateWith {
            OutgoingSmsPart(it, subscriptionId, body = "", state = OutgoingSmsPartState.UNKNOWN)
        }
        (store.rows() - row).sortedDescending().drop(maxRows - 1).forEach { store.write(it, null) }
        store.write(row, OutgoingSmsSnapshotCodec.encode(OutgoingSmsState(mapOf(subscriptionId to bound))))
    }

    /** Row state after [report], or null when the row or part is not ours. */
    fun report(row: Long, part: OutgoingSmsPartId, report: PartReport): TextRowState? {
        val before = OutgoingSmsSnapshotCodec.decode(store.read(row)) ?: return null
        if (before.part(part) == null) return null
        val after = when (report) {
            PartReport.SENT -> OutgoingSmsDispatch.onSentReport(before, part)
            PartReport.REFUSED -> OutgoingSmsDispatch.onSentRefusedReport(before, part)
            PartReport.DELIVERED -> OutgoingSmsDispatch.onDeliveryReport(before, part)
            PartReport.NOT_DELIVERED -> OutgoingSmsDispatch.onDeliveryFailedReport(before, part)
        }
        if (after != before) store.write(row, OutgoingSmsSnapshotCodec.encode(after))
        return rowState(after)
    }

    fun current(row: Long): TextRowState? = OutgoingSmsSnapshotCodec.decode(store.read(row))?.let(::rowState)

    fun forget(row: Long) = store.write(row, null)

    private fun rowState(state: OutgoingSmsState): TextRowState? {
        val parts = state.partsBySubscription.values.flatMap { it.values }
        val messageId = parts.firstOrNull()?.id?.messageId ?: return null
        // One lost part means the reader cannot get the whole text (3GPP TS
        // 23.040 section 9.2.3.24.1), whatever the other parts still report.
        if (parts.any { it.state == OutgoingSmsPartState.FAILED }) return TextRowState.FAILED
        return when (state.messageRollup(messageId)) {
            OutgoingSmsMessageRollup.COMPLETE ->
                if (parts.all { it.state == OutgoingSmsPartState.DELIVERED }) TextRowState.DELIVERED else TextRowState.SENT
            else -> TextRowState.UNCONFIRMED
        }
    }
}

/**
 * Final state of a row when the send call returns: carrier reports already in
 * the ledger win over the dispatcher's own (possibly timed-out) reading.
 */
internal fun settledRowState(ledger: TextRowState?, dispatched: Boolean, unknown: Boolean): TextRowState = when {
    ledger != null && ledger != TextRowState.UNCONFIRMED -> ledger
    dispatched -> TextRowState.SENT
    unknown -> TextRowState.UNCONFIRMED
    else -> TextRowState.FAILED
}

/** How a send call left its row; [recorded] is false when the provider did not take it. */
data class SettledRow(val state: TextRowState, val recorded: Boolean)

/**
 * The outcome told to the user, always the same one the stored row shows: a
 * refused part means failed, even if the call itself ran out of time.
 */
internal fun settledResult(
    result: VoipMessageSendResult,
    row: SettledRow,
    sent: () -> VoipMessageSendResult.Dispatched,
): VoipMessageSendResult {
    val reason = (result as? VoipMessageSendResult.Failed)?.reason
    return when (row.state) {
        TextRowState.SENT, TextRowState.DELIVERED -> result as? VoipMessageSendResult.Dispatched ?: sent()
        // Only a row that really shows the failure can offer the retry.
        TextRowState.FAILED -> VoipMessageSendResult.Failed(
            reason?.takeUnless { it == CARRIER_SEND_UNKNOWN } ?: "carrier_send_partial_failure",
            storedInThread = row.recorded,
        )
        TextRowState.UNCONFIRMED -> VoipMessageSendResult.Failed(
            reason ?: CARRIER_SEND_UNKNOWN, storedInThread = row.recorded, mayHaveLeft = true,
        )
    }
}

/**
 * Decides when a carrier report may change the stored row. While the send call
 * is still running it alone settles the row, so a half-sent text is never
 * offered for retry; afterwards every report corrects the row directly.
 */
class SmsRowReports(
    private val ledger: SmsReportLedger,
    /** A text that failed after its send call ended; nobody is waiting for that answer any more. */
    private val onLateFailure: (Long) -> Unit = {},
    /** False when the provider did not take the change. */
    private val writeRow: (Long, TextRowState) -> Boolean,
) {
    private val sending = mutableSetOf<Long>()

    @Synchronized
    fun open(row: Long, subscriptionId: Int, messageId: String, parts: Int) {
        sending += row
        ledger.open(row, subscriptionId, messageId, parts)
    }

    @Synchronized
    fun settle(row: Long, dispatched: Boolean, unknown: Boolean): SettledRow {
        sending -= row
        val state = settledRowState(ledger.current(row), dispatched, unknown)
        return SettledRow(state, writeRow(row, state))
    }

    @Synchronized
    fun report(row: Long, part: OutgoingSmsPartId, report: PartReport): TextRowState? {
        val before = ledger.current(row)
        val state = ledger.report(row, part, report)
        // Unconfirmed is no news: the row already says so, or "sending".
        if (state != null && state != TextRowState.UNCONFIRMED && row !in sending) {
            val written = writeRow(row, state)
            if (written && state == TextRowState.FAILED && before != TextRowState.FAILED) onLateFailure(row)
        }
        return state
    }

    /**
     * A row still "sending" from a killed process: write what the reports
     * already proved. False when they proved nothing.
     */
    @Synchronized
    fun recover(row: Long): Boolean {
        val state = ledger.current(row)?.takeIf { it != TextRowState.UNCONFIRMED && row !in sending } ?: return false
        writeRow(row, state)
        return true
    }

    @Synchronized
    fun forget(row: Long) = ledger.forget(row)
}

/** The one place that turns carrier reports into provider row state. */
internal object SmsReports {
    /** Provider ERROR_CODE marking "no answer from the radio": shown as not confirmed, never offered for resend. */
    const val ERROR_UNCONFIRMED = 9001

    private var instance: SmsRowReports? = null

    fun of(context: Context): SmsRowReports = synchronized(this) {
        instance ?: context.applicationContext.let { app ->
            SmsRowReports(SmsReportLedger(PrefsStore(app)), { row -> announceFailure(app, row) }) { row, state -> writeRow(app, row, state) }
        }.also { instance = it }
    }

    // commit(), not apply(): the record must exist before the radio is touched,
    // and a report receiver's process may be killed right after it returns.
    private class PrefsStore(app: Context) : SmsReportStore {
        private val prefs = app.getSharedPreferences("carrier_sms_reports", Context.MODE_PRIVATE)
        override fun rows() = prefs.all.keys.mapNotNull(String::toLongOrNull).toSet()
        override fun read(row: Long): String? = prefs.getString(row.toString(), null)
        override fun write(row: Long, text: String?) {
            // putString(key, null) removes the key.
            if (!prefs.edit().putString(row.toString(), text).commit()) {
                smsRoleLogger("SMS_REPORT category=ledger_write_failed")
            }
        }
    }

    /** Says "not sent" in the shade, as for a text whose send call failed. */
    private fun announceFailure(c: Context, row: Long) {
        // Provider read is role-gated (AUDIT Q7); without the role the row cannot
        // be read, and we must not touch the provider.
        if (!org.evensteven.phone.sms.AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            smsRoleLogger("SMS_REPORT category=role_lost")
            return
        }
        runCatching {
            c.contentResolver.query(
                ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, row),
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.SUBSCRIPTION_ID), null, null, null,
            )?.use {
                if (!it.moveToFirst()) return@use
                val address = it.getString(0).orEmpty()
                val threadKey = CarrierSmsHistoryMapper.carrierThreadKey(it.getInt(2), address)
                postCarrierSendResult(
                    c, threadKey, threadKey.hashCode(), address, it.getString(1).orEmpty(),
                    VoipMessageSendResult.Failed("late_report"),
                )
            }
        }.onFailure { smsRoleLogger("SMS_REPORT category=late_notice_failed error=${it.javaClass.simpleName}") }
    }

    // The provider reuses the id of a deleted newest row, so a late report may
    // only ever change an outgoing text, never a received one.
    private const val OUTGOING_ONLY = "${Telephony.Sms.TYPE} IN (${Telephony.Sms.MESSAGE_TYPE_OUTBOX}, " +
        "${Telephony.Sms.MESSAGE_TYPE_SENT}, ${Telephony.Sms.MESSAGE_TYPE_FAILED})"

    private fun writeRow(c: Context, row: Long, state: TextRowState): Boolean {
        // Provider access stops at once when the SMS role is lost (AUDIT Q7).
        // The in-memory ledger was already updated by the caller; the row in the
        // app's own store keeps its honest state without touching the provider.
        if (!org.evensteven.phone.sms.AndroidSmsRoleGate(c).isSmsRoleHeld()) {
            smsRoleLogger("SMS_REPORT category=role_lost")
            return false
        }
        val values = ContentValues().apply {
            val failed = state == TextRowState.FAILED || state == TextRowState.UNCONFIRMED
            put(Telephony.Sms.TYPE, if (failed) Telephony.Sms.MESSAGE_TYPE_FAILED else Telephony.Sms.MESSAGE_TYPE_SENT)
            put(Telephony.Sms.ERROR_CODE, if (state == TextRowState.UNCONFIRMED) ERROR_UNCONFIRMED else 0)
            if (state == TextRowState.DELIVERED) put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_COMPLETE)
        }
        return runCatching {
            c.contentResolver.update(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, row), values, OUTGOING_ONLY, null) > 0
        }.onSuccess {
            // Deleted by the user, or the SMS role is gone.
            if (!it) smsRoleLogger("SMS_REPORT category=row_not_updated")
        }.onFailure {
            smsRoleLogger("SMS_REPORT carrier provider row update failed category=${it.javaClass.simpleName}")
        }.getOrDefault(false)
    }
}

/**
 * Manifest-declared and explicitly addressed, so a SENT or DELIVERED report
 * that arrives after the sender closed, or after the process died, still
 * reaches the text (owner decision on #41: late delivery reports must not be
 * dropped). A sender that is still waiting gets the same report.
 */
class SmsReportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Carrier report about a text we sent: no provider access when the SMS
        // role is lost (AUDIT Q7). The in-memory sender still gets the report so a
        // waiting send call can finish; provider row writes are gated below.
        val roleHeld = org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld()
        val part = intent.getStringExtra(AndroidSmsSender.EXTRA_PART_ID)?.let(AndroidSmsSender::parsePartKey) ?: return
        if (!roleHeld) smsRoleLogger("SMS_REPORT category=role_lost")
        val report = when (intent.action) {
            AndroidSmsSender.SENT_ACTION ->
                if (smsSentResultForCode(resultCode) == SmsSendResult.Sent) PartReport.SENT else PartReport.REFUSED
            AndroidSmsSender.DELIVERED_ACTION -> when (deliveryVerdictOf(intent, resultCode)) {
                DeliveryVerdict.DELIVERED -> PartReport.DELIVERED
                DeliveryVerdict.NOT_DELIVERED -> PartReport.NOT_DELIVERED
                // Still trying, or proves nothing: a later report may settle it.
                DeliveryVerdict.NO_VERDICT -> return smsRoleLogger("SMS_REPORT category=no_verdict part=${part.partIndex}")
            }
            else -> return
        }
        // The radio's own reason (SmsManager.RESULT_*), as received.
        if (report == PartReport.REFUSED) smsRoleLogger("SMS_REPORT category=refused part=${part.partIndex} result_code=$resultCode")
        AndroidSmsSender.routeToLiveSender(part, report)
        val row = intent.getLongExtra(AndroidSmsSender.EXTRA_ROW, -1L).takeIf { it >= 0 } ?: return
        if (!roleHeld) return
        val app = context.applicationContext
        val pending = goAsync()
        worker.execute {
            try {
                val state = SmsReports.of(app).report(row, part, report)
                smsRoleLogger("SMS_REPORT category=${report.name.lowercase()} part=${part.partIndex} row_state=${state?.name?.lowercase()}")
            } catch (e: RuntimeException) {
                smsRoleLogger("SMS_REPORT category=failed error=${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        // One thread: disk and provider work off the main thread, in report order.
        val worker: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "sms-part-reports").apply { isDaemon = true } }
    }
}
