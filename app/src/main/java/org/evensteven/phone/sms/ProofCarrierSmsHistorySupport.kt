package org.evensteven.phone.sms

import org.evensteven.phone.telecom.carrierCountries
import org.evensteven.phone.telecom.homeCountry

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.messaging.mergeBlockedMessages
import org.evensteven.phone.messaging.CarrierSmsSendGateway
import org.evensteven.phone.messaging.CarrierSmsSendOutcome
import org.evensteven.phone.messaging.SubscriptionRef
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.sms.eligibility.MmsLive
import org.evensteven.phone.sms.eligibility.MmsRules
import org.evensteven.phone.sms.eligibility.ProofMmsRuntime
import org.evensteven.smsprovider.InboundMmsRecord
import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsThreadSummary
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
    private var cache: CarrierHistorySnapshot? = null

    @Volatile
    private var blockedCache: List<VoipMessage>? = null

    /** #1509: the last SMS-provider query failure loadHistory swallowed. Each
     * caller clears it with getAndSet before acting, so a failure is reported
     * once by the read that hit it and cannot be stolen by another caller. */
    private val lastReadFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

    /** #1509: Android returned a null cursor: no type, no message ("Android gave no reason"). */
    private class NullCursorException : Exception()

    override fun quickConversations(context: Context): List<VoipConversation> {
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) return emptyList()
        val carrier = quickHistory(
            context,
        ).first
        // #1509 role or consent lost while the quick read was in flight:
        // discard before a failed query is reported the same way.
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) {
            lastReadFailure.getAndSet(null)
            return emptyList()
        }
        lastReadFailure.getAndSet(null)?.let { cause ->
            throw IllegalStateException(
                if (cause is NullCursorException) "carrier_sms_null_cursor"
                else cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName,
                cause,
            )
        }
        return carrier + mmsStubConversations(ProofMmsRuntime.registry.threads())
    }

    override fun conversations(context: Context): List<VoipConversation> {
        val carrier = loadHistory(context).first
        // MMS registry threads surface as stub conversations only while the
        // SMS role is held — the same fail-closed gate loadHistory applies
        // (gate closed: no stubs at all, exactly like carrier rows).
        // #1509 role loss while the read was in flight: discard the result,
        // before a failed query is reported: lost controls never surface as
        // state4 through the read's exception.
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) {
            lastReadFailure.getAndSet(null)
            return emptyList()
        }
        // #1509: a failed SMS query must not read as "no messages": say so.
        lastReadFailure.getAndSet(null)?.let { cause ->
            throw IllegalStateException(
                if (cause is NullCursorException) "carrier_sms_null_cursor"
                else cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName,
                cause,
            )
        }
        return carrier + mmsStubConversations(ProofMmsRuntime.registry.threads())
    }

    override fun messages(context: Context, threadKey: String): List<VoipMessage> {
        // MMS thread content travels through the card host, never as
        // VoipMessage rows: carrier rows serve carrier threads only.
        if (threadKey.startsWith("mms:")) return emptyList()
        if (threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
            return blockedMessages(context)
        } else {
            val loaded = loadHistory(context).second[threadKey].orEmpty()
            // #1509 post-read recheck: role or consent lost while loading must
            // not serve stale rows to an open thread.
            if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) return emptyList()
            return loaded
        }
    }

    override fun blockedMessages(context: Context): List<VoipMessage> {
        // Role gate before cache: a cache hit must never leak rows
        // across a role transition (subagent A F2 residual).
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) {
            blockedCache = null
            return emptyList()
        }
        val rows = org.evensteven.phone.sms.eligibility.loadBlockedCarrierMessages(context)
        val pictures = org.evensteven.phone.sms.eligibility.MmsLive.rows(context, blockedOnly = true)
            .asReversed().map { CarrierSmsHistoryMapper.toMessage(it).copy(threadKey = CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY, isRead = true) }
        // #1509 post-read recheck: role or consent lost while the read was in
        // flight must discard the result, never cache stale blocked rows.
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld() || !textsAgreed(context)) {
            blockedCache = null
            return emptyList()
        }
        return blockedCache ?: blockedHistory(rows, pictures).also { blockedCache = it }
    }

    /**
     * #609 follow-up: blocked_sms.id AUTOINCREMENT is the insert order;
     * ascending PRIMARY keeps the latest-inserted MAX_BLOCKED_ROWS rows
     * (oldest-first among kept) under clock jumps. Wall timestampMs stays
     * display-only; unparseable ids sort oldest-first (dropped first when
     * over the cap).
     */
    internal fun keepLatestBlockedRows(messages: List<VoipMessage>): List<VoipMessage> =
        messages
            .sortedBy { it.id.removePrefix("blocked:").toLongOrNull() ?: Long.MIN_VALUE }
            .takeLast(MAX_BLOCKED_ROWS)

    internal fun blockedHistory(texts: List<VoipMessage>, pictures: List<VoipMessage>): List<VoipMessage> =
        mergeBlockedMessages(keepLatestBlockedRows(texts), pictures)

    override fun markRead(context: Context, threadKey: String): Boolean {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) return false
        loadHistory(context).second[threadKey].orEmpty().filter { !it.isRead && it.id.startsWith("mms:") }.forEach { m ->
            runCatching { context.contentResolver.update(android.net.Uri.parse("content://mms/" + m.id.split(":")[1]), ContentValues().apply { put("read", 1) }, null, null) }
        }
        val ids = loadHistory(context).second[threadKey].orEmpty()
            .filter { !it.isRead }
            .mapNotNull { it.id.removePrefix("carrier:").toLongOrNull() }
        if (ids.isEmpty()) {
            cache = null; blockedCache = null
            return true
        }
        val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
        val selection = "${Telephony.Sms._ID} IN (${ids.joinToString(",")})"
        val updated = runCatching {
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI, values, selection, null,
            ) > 0
        }.getOrDefault(false)
        cache = null; blockedCache = null
        return updated
    }

    override fun deleteThread(context: Context, threadKey: String): Boolean {
        val done = CarrierTextDelete(AndroidCarrierTextStore(context.applicationContext)).thread(threadKey)
        cache = null; blockedCache = null
        return done
    }

    override fun canDelete(context: Context): Boolean = AndroidSmsRoleGate(context).isSmsRoleHeld()

    override fun threadSize(context: Context, threadKey: String): Int? = when {
        threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY -> blockedMessages(context).size
        threadKey.startsWith("mms:") -> messages(context, threadKey).size
        else -> CarrierTextDelete(AndroidCarrierTextStore(context.applicationContext)).size(threadKey)
    }

    override fun deleteMessage(context: Context, messageId: String): Boolean {
        val done = CarrierTextDelete(AndroidCarrierTextStore(context.applicationContext)).message(messageId)
        cache = null; blockedCache = null
        return done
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
        // Several people = one group message (MMS); SMS has a single recipient
        // (3GPP TS 23.040 section 9.2.2.2, TP-Destination-Address).
        val people = MmsRules.recipients(address)
        if (people.size > 1) {
            val started = MmsLive.send(context.applicationContext, subscriptionId, people, null, body)
            cache = null; blockedCache = null
            return if (started) {
                VoipMessageSendResult.Dispatched("carrier-mms", CarrierSmsHistoryMapper.carrierThreadKey(subscriptionId, address, homeCountry(context, subscriptionId)))
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        context.applicationContext,
                        context.getString(org.evensteven.phone.R.string.notif_carrier_not_sent, body.take(120)),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                VoipMessageSendResult.Failed("carrier_group_send_failed")
            }
        }
        // The row exists before the radio is touched: the user sees the text at
        // once, and a process kill in the middle cannot lose it.
        val row = insertProviderRow(
            context, subscriptionId, address, body, Telephony.Sms.MESSAGE_TYPE_OUTBOX,
        )
        // Without a row an unconfirmed text would be shown nowhere, so it does
        // not go out: a definite failure, and the composer keeps the text.
        if (row == null) return VoipMessageSendResult.Failed("not_stored")
        val rowId = row.lastPathSegment?.toLongOrNull() ?: return VoipMessageSendResult.Failed("not_stored")
        inFlight.add(rowId)
        // The provider reuses the id of a deleted newest row: what was recorded
        // for that older text must not speak for this one.
        takenForRetry.rowInserted(rowId)
        val reports = SmsReports.of(context)
        reports.forget(rowId)
        cache = null; blockedCache = null
        // Strictly one at a time, in the order the user pressed Send.
        sendLock.lock()
        val result = try {
            carrierSendOutcome(
                log = { android.util.Log.w(LOG_TAG, "carrier send failed category=$it") },
            ) { handOver -> sendNow(context, gate, subscriptionId, address, body, rowId, handOver) }
        } finally {
            sendLock.unlock()
        }
        // Reports that already arrived win. Later ones still correct the row
        // ([SmsReportReceiver]).
        val settled = reports.settle(
            rowId,
            dispatched = result is VoipMessageSendResult.Dispatched,
            unknown = result.isUnconfirmedSend(),
        )
        inFlight.remove(rowId)
        cache = null; blockedCache = null
        return settledResult(result, settled) {
            VoipMessageSendResult.Dispatched(
                externalMessageId = "carrier:$subscriptionId:$rowId",
                threadKey = CarrierSmsHistoryMapper.carrierThreadKey(subscriptionId, address, homeCountry(context, subscriptionId)),
            )
        }
    }

    override fun takeFailed(context: Context, messageId: String): Boolean {
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
        val id = messageId.removePrefix("carrier:").toLongOrNull() ?: return false
        // The provider's delete count is not reliable across vendors, so the
        // single claim is ours: the first press takes the row, others stop.
        val uri = android.content.ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
        val retryable = runCatching {
            context.contentResolver.query(
                uri, arrayOf(Telephony.Sms.TYPE, Telephony.Sms.ERROR_CODE), null, null, null,
            )?.use {
                it.moveToFirst() && it.getInt(0) == Telephony.Sms.MESSAGE_TYPE_FAILED &&
                    it.getInt(1) != ERROR_UNCONFIRMED
            }
        }.getOrNull() ?: false
        val removed = retryable && takenForRetry.take(id)
        if (removed) {
            SmsReports.of(context).forget(id)
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
        cache = null; blockedCache = null
        return removed
    }

    private fun sendNow(
        context: Context,
        gate: AndroidSmsRoleGate,
        subscriptionId: Int,
        address: String,
        body: String,
        rowId: Long,
        handOver: () -> Unit,
    ): VoipMessageSendResult {
        val ref = SubscriptionRef(subscriptionId, slotIndexOf(context, subscriptionId))
        val dispatcherRef = AtomicReference<OutgoingSmsDispatcher?>(null)
        val manager = AndroidSmsSender.smsManagerFor(context, subscriptionId)
            ?: return VoipMessageSendResult.Failed("no_sms_manager")
        val parts = runCatching { manager.divideMessage(body) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return VoipMessageSendResult.Failed("divide_failed")
        val sender = AndroidSmsSender(
            context, subscriptionId, address,
            // The stored row is written by [SmsReportReceiver] alone.
            onDelivered = { partId -> dispatcherRef.get()?.onDeliveryReport(partId) },
            onSentReport = { partId -> dispatcherRef.get()?.onSentReport(partId) },
            onSentRefusedReport = { partId -> dispatcherRef.get()?.onSentRefusedReport(partId) },
            onDeliveryFailedReport = { partId -> dispatcherRef.get()?.onDeliveryFailedReport(partId) },
            onLateDeliveredReport = { partId -> dispatcherRef.get()?.onDeliveryReport(partId) },
            multipartBodies = parts,
            log = org.evensteven.phone.sms.eligibility.smsRoleLogger,
            row = rowId,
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
        val messageId = UUID.randomUUID().toString()
        val queued = gateway.queueMessage(ref, messageId, parts)
        if (queued !is org.evensteven.phone.messaging.CarrierSmsSendGate.Dispatch) {
            sender.close()
            return VoipMessageSendResult.Failed("carrier_gate_refused")
        }
        // On disk before the radio is touched, so a report can always find it.
        SmsReports.of(context).open(rowId, subscriptionId, messageId, parts.size)
        handOver()
        val outcome = gateway.sendMessage(ref, messageId)
        // Keep the sender listening briefly for its dispatcher; the stored
        // row does not depend on it.
        Thread {
            runCatching { Thread.sleep(DELIVERY_WINDOW_MS) }
            sender.close()
        }.apply { isDaemon = true }.start()
        return when (outcome) {
            is CarrierSmsSendOutcome.Attempted -> when (outcome.rollup.name) {
                "COMPLETE" -> VoipMessageSendResult.Dispatched(
                    externalMessageId = "carrier:$subscriptionId:$messageId",
                    threadKey = CarrierSmsHistoryMapper.carrierThreadKey(
                        subscriptionId, address, homeCountry(context, subscriptionId),
                    ),
                )
                else -> VoipMessageSendResult.Failed(
                    "carrier_send_${outcome.rollup.name.lowercase()}",
                    mayHaveLeft = carrierPartsMayHaveLeft(dispatcher.snapshot().partsOfMessage(messageId)),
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
    ): android.net.Uri? = runCatching {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.TYPE, type)
            put(Telephony.Sms.SUBSCRIPTION_ID, subscriptionId)
        }
        context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
    }.onFailure {
        // Category only: no address/body is ever logged from a provider row.
        android.util.Log.w(
            LOG_TAG,
            "carrier provider row insert failed category=${it.javaClass.simpleName}",
        )
    }.getOrNull()

    /**
     * Outbox rows left by a killed process: their result will never arrive, so
     * they must not show "sending" for ever. Runs once per process.
     */
    private fun failAbandonedOutbox(context: Context) {
        if (!outboxChecked.compareAndSet(false, true)) return
        val skip = inFlight.toList()
        runCatching {
            // Reports may have settled a text whose row was never written.
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_OUTBOX}", null, null,
            )?.use { while (it.moveToNext()) if (it.getLong(0) !in skip) SmsReports.of(context).recover(it.getLong(0)) }
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
                    put(Telephony.Sms.ERROR_CODE, ERROR_UNCONFIRMED)
                },
                "${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_OUTBOX}" +
                    if (skip.isEmpty()) "" else " AND ${Telephony.Sms._ID} NOT IN (${skip.joinToString(",")})",
                null,
            )
        }.onFailure {
            // Abandoned outbox rows would keep showing "sending" forever:
            // record the category instead of swallowing the failure.
            android.util.Log.w(
                LOG_TAG,
                "carrier abandoned outbox cleanup failed category=${it.javaClass.simpleName}",
            )
        }
    }

    override fun sendPicture(context: Context, subscriptionId: Int, address: String, picture: android.net.Uri, text: String): VoipMessageSendResult {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) {
            // #1153: the closed role gate is the cause; the caller gets the
            // category so the refusal names it instead of a generic failure.
            return VoipMessageSendResult.Failed("sms_role_not_held")
        }
        var refusal: String? = null
        val started = MmsLive.send(context.applicationContext, subscriptionId, MmsRules.recipients(address), picture, text) { refusal = it }
        cache = null; blockedCache = null
        return if (started) {
            VoipMessageSendResult.Dispatched(
                "carrier-mms",
                CarrierSmsHistoryMapper.carrierThreadKey(subscriptionId, address, homeCountry(context, subscriptionId)),
            )
        } else {
            VoipMessageSendResult.Failed(
                if (refusal == "picture_too_large") context.getString(org.evensteven.phone.R.string.messages_mms_picture_too_large)
                else "picture_not_sent",
            )
        }
    }

    override fun retryPictureSend(context: Context, messageId: String): VoipMessageSendResult {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) {
            // #1153 sibling: retrying a picture with the role lost must name
            // the cause, not vanish into a bare false and a generic toast.
            return VoipMessageSendResult.Failed("sms_role_not_held")
        }
        val row = messageId.removePrefix("mms:").substringBefore(':').toLongOrNull()
            ?: return VoipMessageSendResult.Failed("picture_not_sent")
        val started = MmsLive.resend(context.applicationContext, row)
        cache = null; blockedCache = null
        return if (started) VoipMessageSendResult.Dispatched("carrier-mms") else VoipMessageSendResult.Failed("picture_not_sent")
    }

    override fun retryPictureDownload(context: Context, messageId: String): Boolean {
        val row = messageId.removePrefix("mms:").substringBefore(':').toLongOrNull() ?: return false
        return org.evensteven.phone.sms.eligibility.MmsLive.retryRow(context.applicationContext, row).also { cache = null; blockedCache = null }
    }

    override fun startObserving(
        context: Context,
        onHeldTextsChecked: () -> Unit,
        onChange: () -> Unit,
    ): AutoCloseable {
        // Registration starts a fresh observation window: drop any cache
        // left stale while no observer was registered (dispose window).
        cache = null; blockedCache = null
        // App-start duty: re-notice held texts never yet announced (their
        // kept copies are invisible in history). Background, like the
        // pending-download retry in loadHistory.
        fun surfaceHeldTexts() = Thread {
            org.evensteven.phone.sms.eligibility.checkHeldTexts(
                queue = { org.evensteven.phone.sms.eligibility.surfaceHeldQueue(context.applicationContext) },
                journal = { org.evensteven.phone.sms.eligibility.notifyHeldTexts(context.applicationContext) },
                checked = onHeldTextsChecked,
            )
        }.start()
        surfaceHeldTexts()
        val state = ProofObservingState(context, onChange)
        val observer = object : android.database.ContentObserver(
            android.os.Handler(android.os.Looper.getMainLooper()),
        ) {
            override fun onChange(selfChange: Boolean) {
                cache = null; blockedCache = null
                MessageLoadDiagnostics.shared.storeChanged()
                if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) {
                    state.detachObserver(this)
                    state.armRegainWatcher { state.registerObservers(this); surfaceHeldTexts() }
                    // #1509 role loss while the list is open: reload so the
                    // screen says what happened instead of stale rows.
                    onChange()
                    return
                }
                onChange()
            }
        }
        // Provider observers are role-gated (AUDIT Q7): do not watch the SMS/MMS
        // provider when we are not the default SMS app. Instead of a dead
        // no-op, watch for the role returning and register then, so texts
        // arriving after a regain are seen without an activity restart.
        // Main's three URIs (Sms, Mms, mms-sms) are kept, all gated together.
        fun registerAll() {
            if (state.observerRegistered) return
            context.contentResolver.registerContentObserver(
                Telephony.Sms.CONTENT_URI, true, observer,
            )
            context.contentResolver.registerContentObserver(
                Telephony.Mms.CONTENT_URI, true, observer,
            )
            context.contentResolver.registerContentObserver(android.net.Uri.parse("content://mms-sms/"), true, observer)
            state.markRegistered()
        }
        val heldAtStart = runCatching { AndroidSmsRoleGate(context).isSmsRoleHeld() }.getOrDefault(false)
        if (heldAtStart) {
            registerAll()
        } else {
            // Held texts stayed queued while another app had the role.
            state.armRegainWatcher { registerAll(); surfaceHeldTexts() }
        }
        return AutoCloseable { state.close(observer) }
    }

    // ------------------------------------------------------------------
    // #42 residual Messages wiring: proof MMS registry behind the same
    // fail-closed role gate as carrier history.
    // ------------------------------------------------------------------

    override fun mmsAccessHeld(context: Context): Boolean =
        AndroidSmsRoleGate(context).isSmsRoleHeld()

    override fun mmsThreadRecords(context: Context, threadKey: String): List<InboundMmsRecord> {
        // Gate first, registry second: a closed gate must never leak rows
        // across a role transition (same rule as blockedMessages).
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return emptyList()
        return ProofMmsRuntime.registry.thread(threadKey)?.messages.orEmpty()
    }

    override fun mmsDownload(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean {
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
        val record = ProofMmsRuntime.controller.download(subscriptionId, transactionId)
        ProofMmsRuntime.bumpVersion()
        // Chosen return: true only when the record now holds READY bytes
        // (unknown record -> null -> false; failed fetch -> FAILED -> false).
        return record?.transferState == InboundMmsTransferState.READY
    }

    override fun mmsCancel(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean {
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
        val record = ProofMmsRuntime.controller.cancel(subscriptionId, transactionId)
        ProofMmsRuntime.bumpVersion()
        // Chosen return: true when the record existed (unknown record ->
        // null -> false); a settled record returns unchanged, true.
        return record != null
    }

    override fun mmsReleaseTemp(
        context: Context,
        subscriptionId: Int,
        transactionId: String,
    ): Boolean {
        // Deliberately NOT gate-checked: the RoleLost release must work after
        // the role was lost, so a closed gate must not turn it into a no-op.
        val released = ProofMmsRuntime.controller.releaseTemp(subscriptionId, transactionId)
        if (released) ProofMmsRuntime.bumpVersion()
        return released
    }

    override fun mmsVersion(): Int = ProofMmsRuntime.versionValue

    /**
     * Stub [VoipConversation] per registry thread, so MainActivity can open
     * the thread (it requires an existing conversation for the thread key).
     *
     * Proof-slice choices, documented because the MMS model carries no
     * timestamp or preview: [lastMessagePreview] empty, [lastTimestampMs] 0
     * (threads sink below timestamped carrier/SIP threads in the
     * newest-first list) and [unreadCount] 0. Display fields come from the
     * thread's first record: [remoteAddress] its sender id, and
     * [remoteDisplayName] its participants joined ", " (a group thread
     * shows every participant, a direct thread the single peer).
     */
    internal fun mmsStubConversations(summaries: List<MmsThreadSummary>): List<VoipConversation> =
        summaries.mapNotNull { summary ->
            val first = summary.messages.firstOrNull()?.message ?: return@mapNotNull null
            VoipConversation(
                threadKey = summary.key.value,
                accountId = "carrier:${summary.key.subscriptionId}",
                remoteAddress = first.senderId,
                remoteDisplayName = first.participants.joinToString(", "),
                lastMessagePreview = "",
                lastTimestampMs = 0,
                unreadCount = 0,
                transport = VoipMessageTransport.CARRIER_SMS,
                // #609 merged identity: latest registered MMS record's
                // messageId (registration order), so a new record in the
                // thread bumps its merged seq like any other last message.
                lastMessageId = summary.messages.lastOrNull()?.message?.messageId,
            )
        }

    private fun slotIndexOf(context: Context, subscriptionId: Int): Int =
        try {
            android.telephony.SubscriptionManager.from(context)
                .getActiveSubscriptionInfo(subscriptionId)
                ?.simSlotIndex ?: 0
        } catch (e: SecurityException) {
            0
        }

    /** The role can be given in Android's settings, without our explanation. */
    private fun textsAgreed(context: Context): Boolean =
        RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)

    private fun quickHistory(
        context: Context,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld() || !textsAgreed(context)) return emptyList<VoipConversation>() to emptyMap()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.SUBSCRIPTION_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS,
            Telephony.Sms.ERROR_CODE,
        )
        fun smsRow(cursor: android.database.Cursor) = CarrierSmsHistoryMapper.CarrierSmsRow(
            providerId = cursor.getLong(0),
            subscriptionId = cursor.getInt(1),
            address = cursor.getString(2).orEmpty(),
            body = cursor.getString(3).orEmpty(),
            dateMs = cursor.getLong(4),
            type = cursor.getInt(5),
            read = cursor.getInt(6) != 0,
            delivered = !cursor.isNull(7) && cursor.getInt(7) == Telephony.Sms.STATUS_COMPLETE,
            unconfirmed = cursor.getInt(8) == ERROR_UNCONFIRMED,
        )
        val smsRows = runCatching {
            val q = context.contentResolver.query(
                Telephony.Sms.CONTENT_URI, projection, null, null, "${Telephony.Sms._ID} DESC",
            )
            if (q == null) throw NullCursorException()
            q.use { cursor ->
                val out = mutableListOf<CarrierSmsHistoryMapper.CarrierSmsRow>()
                while (cursor.moveToNext()) out += smsRow(cursor)
                out
            }
        }.getOrElse {
            lastReadFailure.compareAndSet(null, it)
            emptyList()
        }
        return CarrierSmsHistoryMapper.mapHistory(smsRows + emptyList(), homeCountry(context))
    }

    private fun loadHistory(
        context: Context,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        // Role gate BEFORE the cache: a stale warm cache must never serve SIM
        // rows after the role is lost (they stay listed until restart); with
        // the role gone the list drops at once, texts untouched, and they come
        // back when the role returns (fresh read behind the gate).
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld() || !textsAgreed(context)) {
            cache = null
            MessageLoadDiagnostics.shared.roleGateClosed()
            return emptyList<VoipConversation>() to emptyMap()
        }
        val countries = carrierCountries(context)
        cache?.forCountries(countries)?.let { history ->
            MessageLoadDiagnostics.shared.cacheHit()
            return history
        }
        val run = MessageLoadDiagnostics.shared.begin()
        try {
            return readHistory(context, run, countries)
        } catch (e: Throwable) {
            run.aborted(e)
            throw e
        }
    }

    private fun readHistory(
        context: Context,
        run: MessageLoadDiagnostics.Run,
        countries: Map<Int, String>,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        failAbandonedOutbox(context)
        run.stage = MessageLoadDiagnostics.Stage.SETTLE
        MmsLive.settleAbandoned(context)
        // App-start/history-load duty: retry pending picture downloads in background.
        // Kept texts and pictures first: the role may just have come back (#1513).
        Thread {
            val app = context.applicationContext
            runCatching { org.evensteven.phone.sms.eligibility.retryFailedProviderInserts(app) }
            runCatching { org.evensteven.phone.sms.eligibility.MmsLive.finishKept(app) }
            runCatching { org.evensteven.phone.sms.eligibility.MmsLive.retryPending(app) }
        }.start()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.SUBSCRIPTION_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.STATUS,
            Telephony.Sms.ERROR_CODE,
        )
        fun smsRow(cursor: android.database.Cursor) = CarrierSmsHistoryMapper.CarrierSmsRow(
            providerId = cursor.getLong(0),
            subscriptionId = cursor.getInt(1),
            address = cursor.getString(2).orEmpty(),
            body = cursor.getString(3).orEmpty(),
            dateMs = cursor.getLong(4),
            type = cursor.getInt(5),
            read = cursor.getInt(6) != 0,
            delivered = !cursor.isNull(7) &&
                cursor.getInt(7) == Telephony.Sms.STATUS_COMPLETE,
            unconfirmed = cursor.getInt(8) == ERROR_UNCONFIRMED,
        )
        run.stage = MessageLoadDiagnostics.Stage.SMS_QUERY
        val smsRows = runCatching {
            val q = context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                // #609 follow-up: _ID is the provider's insert order (persisted
                // at insert); DESC primary keeps the rows arrival-newest inside
                // any window under clock jumps. Wall DATE stays display-only
                // (rows carry dateMs for display). #1110: the history load no
                // longer caps at MAX_ROWS newest-first across all threads —
                // every row loads, so no conversation (or older message inside
                // one) can vanish behind the cap.
                "${Telephony.Sms._ID} DESC",
            )
            if (q == null) throw NullCursorException()
            q.use { cursor ->
                val out = mutableListOf<CarrierSmsHistoryMapper.CarrierSmsRow>()
                while (cursor.moveToNext()) out += smsRow(cursor).also { run.smsRows = out.size + 1 }
                out
            }
        }.onFailure { e ->
            // #1509: a failed query is a read failure, never a silent empty list.
            lastReadFailure.compareAndSet(null, e)
            if (e is NullCursorException) run.nullCursor() else run.failed(e)
        }.getOrDefault(emptyList())
        // #1110: the loads above are uncapped, so every thread's latest row
        // (and every older row inside it) is already among [smsRows]/[mmsRows];
        // the per-thread latest-row backfill #1127 added is superseded and gone.
        run.stage = MessageLoadDiagnostics.Stage.MMS_QUERY
        val mmsRows = org.evensteven.phone.sms.eligibility.MmsLive.rows(context, run)
        run.stage = MessageLoadDiagnostics.Stage.MAPPING
        val mapped = CarrierSmsHistoryMapper.mapHistory(smsRows + mmsRows, regionForSubscription = countries::get)
        // #1509: a failed read never poisons the cache with a partial result.
        if (lastReadFailure.get() == null) {
            mapped.also {
                cache = CarrierHistorySnapshot(countries, it)
                run.finished(it.first.size)
            }
        } else {
            run.finished(mapped.first.size)
        }
        return mapped
    }

    private companion object {
        const val LOG_TAG = "EvenStevenCarrierSms"
        // History cap lifted (#1110): the load reads every row in one _id DESC
        // query instead of capping newest-first across threads, so no
        // conversation (or older message inside one) can vanish behind the cap.
        // Cost, deliberate: a whole-store full-row read at Messages open,
        // bounded by store size (no silent 500->5000 raise); kept uncapped so
        // history per thread is complete. The const stays because the
        // SQL-mirror pin reads it.
        const val MAX_ROWS = 500
        const val MAX_BLOCKED_ROWS = 500
        const val ERROR_UNCONFIRMED = SmsReports.ERROR_UNCONFIRMED
        const val DELIVERY_WINDOW_MS = 120_000L

        // Fair lock: queued sends leave in the order they were requested.
        val sendLock = java.util.concurrent.locks.ReentrantLock(true)
        val takenForRetry = CarrierRetryClaims()
        val inFlight: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val outboxChecked = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}

/** A warm history is valid only for the subscription map used to group its rows. */
internal class CarrierHistorySnapshot(
    private val countries: Map<Int, String>,
    private val history: Pair<List<VoipConversation>, Map<String, List<VoipMessage>>>,
) {
    fun forCountries(current: Map<Int, String>) = history.takeIf { current == countries }
}
