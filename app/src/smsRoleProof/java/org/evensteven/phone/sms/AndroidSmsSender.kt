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
    private val sentTimeoutMs: Long = DEFAULT_SENT_TIMEOUT_MS,
) : OutgoingSmsSender {

    private val appContext = context.applicationContext
    private val registered = AtomicBoolean(false)
    private val pending = ConcurrentHashMap<String, PendingPart>()

    private class PendingPart(
        val partId: OutgoingSmsPartId,
        val latch: CountDownLatch,
        val result: AtomicReference<SmsSendResult>,
    )

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(receivedContext: Context?, intent: Intent?) {
            val key = intent?.getStringExtra(EXTRA_PART_ID) ?: return
            val pendingPart = pending[key] ?: return
            when (intent.action) {
                SENT_ACTION -> {
                    pendingPart.result.set(smsSentResultForCode(resultCode))
                    pendingPart.latch.countDown()
                }
                DELIVERED_ACTION -> {
                    if (resultCode == Activity.RESULT_OK) {
                        runCatching { onDelivered(pendingPart.partId) }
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
        val entry = PendingPart(part.id, CountDownLatch(1), AtomicReference(SmsSendResult.Uncertain))
        pending[key] = entry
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

    /** Unregister the callback receiver; safe to call more than once. */
    fun close() {
        if (registered.getAndSet(false)) {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
        pending.clear()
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
