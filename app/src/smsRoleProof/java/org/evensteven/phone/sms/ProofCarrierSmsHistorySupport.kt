package org.evensteven.phone.sms

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.CarrierSmsSendGateway
import org.evensteven.phone.messaging.CarrierSmsSendOutcome
import org.evensteven.phone.messaging.SubscriptionRef
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsEligibilityProvider
import org.evensteven.smsprovider.SmsSubscriptionResolver

/**
 * Proof-flavor carrier-SMS history for the Messages screen (issue #42
 * overnight §1-B). Registered via META-INF/services; absent in
 * release builds, where [CarrierSmsHistoryHolder] answers empty and
 * the Messages surface stays SIP-only.
 *
 * Reads are role-gated (default-SMS holder only, fail-closed empty),
 * capped, and mapped through the pure :data
 * [CarrierSmsHistoryMapper]. Sends go through the #41 carrier stack
 * on the thread's already-bound subscription — never re-resolved to
 * another SIM or transport. [send] blocks on the sent-report latch
 * and must be called off the main thread.
 */
class ProofCarrierSmsHistorySupport : CarrierSmsHistorySupport {

    // Last provider snapshot; invalidated by markRead/send so the next
    // read re-queries. Volatile: reads happen on the composition thread,
    // writes on the send/markRead worker threads.
    @Volatile
    private var cache:
        Pair<List<VoipConversation>, Map<String, List<VoipMessage>>>? = null

    override fun conversations(context: Context): List<VoipConversation> =
        loadHistory(context).first

    override fun messages(context: Context, threadKey: String): List<VoipMessage> =
        loadHistory(context).second[threadKey].orEmpty()

    override fun markRead(context: Context, threadKey: String): Boolean {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) return false
        val ids = loadHistory(context).second[threadKey].orEmpty()
            .filter { !it.isRead }
            .mapNotNull { it.id.removePrefix("carrier:").toLongOrNull() }
        if (ids.isEmpty()) return true
        val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
        val selection = "${Telephony.Sms._ID} IN (${ids.joinToString(",")})"
        val updated = runCatching {
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI, values, selection, null,
            ) > 0
        }.getOrDefault(false)
        cache = null
        return updated
    }

    override fun send(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
    ): VoipMessageSendResult {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) {
            return VoipMessageSendResult.Failed("sms_role_not_held")
        }
        if (subscriptionId < 0 || address.isBlank() || body.isBlank()) {
            return VoipMessageSendResult.Failed("invalid_carrier_send")
        }
        val ref = SubscriptionRef(subscriptionId, slotIndexOf(context, subscriptionId))
        val dispatcherRef = AtomicReference<OutgoingSmsDispatcher?>(null)
        val sender = AndroidSmsSender(
            context, subscriptionId, address,
            onDelivered = { partId -> dispatcherRef.get()?.onDeliveryReport(partId) },
        )
        val dispatcher = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { id -> if (id == subscriptionId) sender else null },
            SmsEligibilityProvider {
                if (gate.isSmsRoleHeld()) SmsEligibility.READY else SmsEligibility.NOT_HELD
            },
        )
        dispatcherRef.set(dispatcher)
        val gateway = CarrierSmsSendGateway(
            dispatcher,
            resolveSubscriptionId = { it.subscriptionId },
        )
        val manager = AndroidSmsSender.smsManagerFor(context, subscriptionId)
            ?: run {
                sender.close()
                return VoipMessageSendResult.Failed("no_sms_manager")
            }
        val parts = runCatching { manager.divideMessage(body) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: run {
                sender.close()
                return VoipMessageSendResult.Failed("divide_failed")
            }
        val messageId = UUID.randomUUID().toString()
        val queued = gateway.queueMessage(ref, messageId, parts)
        if (queued !is org.evensteven.phone.messaging.CarrierSmsSendGate.Dispatch) {
            sender.close()
            return VoipMessageSendResult.Failed("carrier_gate_refused")
        }
        val outcome = gateway.sendMessage(ref, messageId)
        // Default-SMS-app duty (overnight §1-B.4): SmsManager does not
        // persist our outgoing rows, so history would lose our side.
        // Write the sent/failed provider row ourselves, then drop the
        // cache so the next read re-queries and shows it.
        if (outcome is CarrierSmsSendOutcome.Attempted) {
            val type = if (outcome.rollup.name == "COMPLETE") {
                Telephony.Sms.MESSAGE_TYPE_SENT
            } else {
                Telephony.Sms.MESSAGE_TYPE_FAILED
            }
            insertProviderRow(context, subscriptionId, address, body, type)
        }
        cache = null
        // Keep the callback receiver registered briefly for delivery
        // reports, mirroring the proof compose lifetime.
        Thread {
            runCatching { Thread.sleep(DELIVERY_WINDOW_MS) }
            sender.close()
        }.apply { isDaemon = true }.start()
        return when (outcome) {
            is CarrierSmsSendOutcome.Attempted -> when (outcome.rollup.name) {
                "COMPLETE" -> VoipMessageSendResult.Dispatched(
                    externalMessageId = "carrier:$subscriptionId:$messageId",
                    threadKey = CarrierSmsHistoryMapper.carrierThreadKey(
                        subscriptionId, address,
                    ),
                )
                else -> VoipMessageSendResult.Failed(
                    "carrier_send_${outcome.rollup.name.lowercase()}",
                )
            }
            is CarrierSmsSendOutcome.Blocked ->
                VoipMessageSendResult.Failed("carrier_gate_refused")
        }
    }

    private fun insertProviderRow(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
        type: Int,
    ): Boolean = runCatching {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.TYPE, type)
            put(Telephony.Sms.SUBSCRIPTION_ID, subscriptionId)
        }
        context.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values) != null
    }.getOrDefault(false)

    override fun startObserving(
        context: Context,
        onChange: () -> Unit,
    ): AutoCloseable {
        val observer = object : android.database.ContentObserver(
            android.os.Handler(android.os.Looper.getMainLooper()),
        ) {
            override fun onChange(selfChange: Boolean) {
                cache = null
                onChange()
            }
        }
        context.contentResolver.registerContentObserver(
            Telephony.Sms.CONTENT_URI, true, observer,
        )
        return AutoCloseable {
            runCatching {
                context.contentResolver.unregisterContentObserver(observer)
            }
        }
    }

    private fun slotIndexOf(context: Context, subscriptionId: Int): Int =
        runCatching {
            android.telephony.SubscriptionManager.from(context)
                .getActiveSubscriptionInfo(subscriptionId)
                ?.simSlotIndex
        }.getOrNull() ?: 0

    private fun loadHistory(
        context: Context,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        cache?.let { return it }
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) return emptyList<VoipConversation>() to emptyMap()
        val rows = runCatching {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.SUBSCRIPTION_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val out = mutableListOf<CarrierSmsHistoryMapper.CarrierSmsRow>()
                while (cursor.moveToNext() && out.size < MAX_ROWS) {
                    out += CarrierSmsHistoryMapper.CarrierSmsRow(
                        providerId = cursor.getLong(0),
                        subscriptionId = cursor.getInt(1),
                        address = cursor.getString(2).orEmpty(),
                        body = cursor.getString(3).orEmpty(),
                        dateMs = cursor.getLong(4),
                        type = cursor.getInt(5),
                        read = cursor.getInt(6) != 0,
                    )
                }
                out
            }.orEmpty()
        }.getOrDefault(emptyList())
        return CarrierSmsHistoryMapper.mapHistory(rows).also { cache = it }
    }

    private companion object {
        const val MAX_ROWS = 500
        const val DELIVERY_WINDOW_MS = 10_000L
    }
}
