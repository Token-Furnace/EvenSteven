package org.evensteven.phone.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.smsprovider.OutgoingSmsPart
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.OutgoingSmsSender
import org.evensteven.smsprovider.SmsSendResult

/** Pure sent-result mapping (unit-testable without Android radio state). */
fun smsSentResultForCode(resultCode: Int): SmsSendResult =
    if (resultCode == Activity.RESULT_OK) SmsSendResult.Sent else SmsSendResult.Failed

/**
 * Submit-vs-close guard (review HOLD #564): close() shuts the delivery
 * executor down while a DELIVERED broadcast may still be in flight on
 * the main thread. A rejected submit must drop quietly — the sender is
 * closing anyway and the receiver is being unregistered — never crash
 * the broadcast dispatch.
 */
internal fun submitDeliveredCallback(
    executor: java.util.concurrent.Executor,
    partId: OutgoingSmsPartId,
    callback: (OutgoingSmsPartId) -> Unit,
) {
    try {
        executor.execute { runCatching { callback(partId) } }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        // Sender closing; drop the late report.
    }
}

/**
 * Live [OutgoingSmsSender] over [SmsManager] for one explicit subscription
 * and one fixed destination (proof flavor, #41 activation slice).
 *
 * The FSM sender contract is synchronous; the carrier sent broadcast is
 * awaited on a latch (callers must dispatch off the main thread — the
 * compose activity runs this on a worker). Timeout or a throw from the
 * radio layer maps to [SmsSendResult.Uncertain] (never a definitive
 * Failed when acceptance cannot be ruled out; no automatic resend).
 * Delivery reports forward to [onDelivered] while this sender is open.
 * Recipient/body are never logged; only [SmsSendResult] categories leave.
 */
class AndroidSmsSender(
    context: Context,
    override val subscriptionId: Int,
    private val destinationAddress: String,
    private val onDelivered: (OutgoingSmsPartId) -> Unit = {},
    /** Carrier SENT broadcast accepted the part (issue #41 late-report gate wiring). */
    private val onSentReport: (OutgoingSmsPartId) -> Unit = {},
    /** Carrier SENT broadcast definitively refused the part. */
    private val onSentRefusedReport: (OutgoingSmsPartId) -> Unit = {},
    /** Carrier DELIVERED broadcast reported delivery failed. */
    private val onDeliveryFailedReport: (OutgoingSmsPartId) -> Unit = {},
    /**
     * Carrier DELIVERED broadcast accepted the part after its pending entry
     * was already gone (close() cleared it, or an earlier DELIVERED removed
     * it): state reconciliation without the [onDelivered] side effects.
     */
    private val onLateDeliveredReport: (OutgoingSmsPartId) -> Unit = {},
    private val sentTimeoutMs: Long = DEFAULT_SENT_TIMEOUT_MS,
    /** All parts of the one message this sender carries; more than one = one concatenated SMS. */
    private val multipartBodies: List<String> = emptyList(),
    /** Category-only failure lines (no recipient/body/part id details); never allowed to escape. */
    private val log: (String) -> Unit = {},
) : OutgoingSmsSender {

    private val appContext = context.applicationContext
    private val registered = AtomicBoolean(false)
    private val pending = ConcurrentHashMap<String, PendingPart>()

    // Kept apart from [pending]: a delivery report removes the pending entry and
    // may arrive before the dispatcher waits for that part.
    private val multipartEntries = ConcurrentHashMap<String, PendingPart>()

    private class PendingPart(
        val partId: OutgoingSmsPartId,
        val latch: CountDownLatch,
        val result: AtomicReference<SmsSendResult>,
    )

    // Delivery reports must never run on the broadcast (main) thread:
    // onDelivered takes the dispatcher lock, which dispatchMessage holds
    // while awaiting sent reports that themselves need the main thread —
    // a 3-part text froze the app for 2x sent-timeout (claude-mms-sim
    // device repro). A single daemon thread preserves report order.
    private val deliveryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sms-delivered-callback").apply { isDaemon = true }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(receivedContext: Context?, intent: Intent?) {
            val key = intent?.getStringExtra(EXTRA_PART_ID) ?: return
            val action = intent.action ?: return
            // The report routes to the carrier-SMS state machine by part id
            // even when its pending entry is gone (late after close(), or
            // after an earlier DELIVERED removed it): #474 unknown-part
            // semantics decide truthfully instead of dropping the report.
            val partId = parsePartKey(key) ?: return
            val pendingPart = pending[key]
            // A DELIVERED report removes the pending entry before the part's
            // SENT report may arrive (reordered callbacks), so the latch and
            // result live on until close() through [multipartEntries].
            val latchPart = pendingPart ?: multipartEntries[key]
            when (action) {
                SENT_ACTION -> {
                    latchPart?.let {
                        it.result.set(smsSentResultForCode(resultCode))
                        it.latch.countDown()
                    }
                    val callback =
                        if (resultCode == Activity.RESULT_OK) onSentReport else onSentRefusedReport
                    submitDeliveredCallback(deliveryExecutor, partId, callback)
                }
                DELIVERED_ACTION -> {
                    if (resultCode == Activity.RESULT_OK) {
                        if (pendingPart != null) {
                            submitDeliveredCallback(
                                deliveryExecutor,
                                pendingPart.partId,
                                onDelivered,
                            )
                        } else {
                            // Pending entry gone: reconcile state truthfully
                            // without re-running the [onDelivered] side effects
                            // (an already-delivered duplicate must not double-count).
                            submitDeliveredCallback(
                                deliveryExecutor,
                                partId,
                                onLateDeliveredReport,
                            )
                        }
                    } else {
                        // The carrier reports delivery failed: record the
                        // category instead of silently dropping it — the
                        // part otherwise reads as SENT awaiting delivery
                        // forever with no trace of the failure.
                        runCatching {
                            log("SMS_DELIVERED category=delivery_failed part=${partId.partIndex}")
                        }
                        submitDeliveredCallback(
                            deliveryExecutor,
                            partId,
                            onDeliveryFailedReport,
                        )
                    }
                    pending.remove(key)
                }
            }
        }
    }

    override fun send(part: OutgoingSmsPart): SmsSendResult {
        if (part.subscriptionId != subscriptionId) return SmsSendResult.Failed
        if (!AndroidSmsRoleGate(appContext).isSmsRoleHeld()) return SmsSendResult.Failed
        val manager = smsManagerFor(appContext, subscriptionId) ?: return SmsSendResult.Failed
        ensureReceiverRegistered()
        val key = partKey(part.id)
        if (multipartBodies.size > 1) return sendAsMultipart(manager, part, key)
        val entry = PendingPart(part.id, CountDownLatch(1), AtomicReference(SmsSendResult.Uncertain))
        pending[key] = entry
        // Kept beside [pending] so a DELIVERED report that removes the pending
        // entry before this part's SENT report arrives (reordered callbacks)
        // still releases the sent latch instead of timing out.
        multipartEntries[key] = entry
        val sentIntent = Intent(SENT_ACTION).apply {
            setPackage(appContext.packageName)
            putExtra(EXTRA_PART_ID, key)
        }
        val deliveredIntent = Intent(DELIVERED_ACTION).apply {
            setPackage(appContext.packageName)
            putExtra(EXTRA_PART_ID, key)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val sentPi = PendingIntent.getBroadcast(appContext, part.id.hashCode(), sentIntent, flags)
        val deliveredPi = PendingIntent.getBroadcast(
            appContext, part.id.hashCode() xor 0x5eed, deliveredIntent, flags,
        )
        try {
            manager.sendTextMessage(destinationAddress, null, part.body, sentPi, deliveredPi)
        } catch (_: RuntimeException) {
            // The carrier may already have accepted the part before the
            // throw; ambiguous by contract, never a definitive failure.
            return SmsSendResult.Uncertain
        }
        val completed = try {
            entry.latch.await(sentTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (completed) entry.result.get() else SmsSendResult.Uncertain
    }

    /**
     * One long text = ONE concatenated SMS (sendMultipartTextMessage), so the
     * receiver joins it again. Part 0 hands every part to the modem; the later
     * parts only wait for their own sent report.
     */
    private fun sendAsMultipart(manager: SmsManager, part: OutgoingSmsPart, key: String): SmsSendResult {
        if (part.id.partIndex == 0) {
            val sent = ArrayList<PendingIntent>()
            val delivered = ArrayList<PendingIntent>()
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            multipartBodies.indices.forEach { index ->
                val id = OutgoingSmsPartId(part.id.messageId, index)
                val k = partKey(id)
                val partEntry = PendingPart(id, CountDownLatch(1), AtomicReference(SmsSendResult.Uncertain))
                pending[k] = partEntry
                multipartEntries[k] = partEntry
                sent += PendingIntent.getBroadcast(
                    appContext, id.hashCode(),
                    Intent(SENT_ACTION).setPackage(appContext.packageName).putExtra(EXTRA_PART_ID, k), flags,
                )
                delivered += PendingIntent.getBroadcast(
                    appContext, id.hashCode() xor 0x5eed,
                    Intent(DELIVERED_ACTION).setPackage(appContext.packageName).putExtra(EXTRA_PART_ID, k), flags,
                )
            }
            try {
                manager.sendMultipartTextMessage(
                    destinationAddress, null, ArrayList(multipartBodies), sent, delivered,
                )
            } catch (_: RuntimeException) {
                return SmsSendResult.Uncertain
            }
        }
        // No entry means part 0 never registered this part, so this sender
        // never handed it to the modem: definitively not sent (Failed),
        // not the ambiguous "may have been sent" (Uncertain).
        val entry = multipartEntries[key] ?: return SmsSendResult.Failed
        val completed = try {
            entry.latch.await(sentTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        return if (completed) entry.result.get() else SmsSendResult.Uncertain
    }

    /** Unregister the callback receiver; safe to call more than once. */
    fun close() {
        if (registered.getAndSet(false)) {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
        // No new broadcasts after the unregister above, but reports already
        // queued on the delivery executor must surface before close()
        // returns: a late report inside the delivery window is the bug this
        // sender exists to keep, so drain (never drop) what was accepted.
        deliveryExecutor.shutdown()
        runCatching { deliveryExecutor.awaitTermination(2, TimeUnit.SECONDS) }
        pending.clear()
        multipartEntries.clear()
    }

    private fun ensureReceiverRegistered() {
        if (!registered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(SENT_ACTION)
            addAction(DELIVERED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
    }

    companion object {
        const val DEFAULT_SENT_TIMEOUT_MS = 30_000L
        private const val SENT_ACTION = "org.evensteven.phone.sms.SENT_PART"
        private const val DELIVERED_ACTION = "org.evensteven.phone.sms.DELIVERED_PART"
        private const val EXTRA_PART_ID = "part_id"

        fun partKey(partId: OutgoingSmsPartId): String = "${partId.messageId}|${partId.partIndex}"

        fun parsePartKey(key: String): OutgoingSmsPartId? {
            val idx = key.lastIndexOf('|')
            if (idx <= 0) return null
            val index = key.substring(idx + 1).toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return runCatching { OutgoingSmsPartId(key.substring(0, idx), index) }.getOrNull()
        }

        /** SmsManager for [subscriptionId], or null when it cannot be bound. */
        fun smsManagerFor(context: Context, subscriptionId: Int): SmsManager? = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
            } else if (subscriptionId == SubscriptionManager.getDefaultSmsSubscriptionId()) {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } else {
                null
            }
        }.getOrNull()
    }
}
