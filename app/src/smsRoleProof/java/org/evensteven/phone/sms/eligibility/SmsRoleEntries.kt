package org.evensteven.phone.sms.eligibility

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.phone.messaging.CarrierSmsSendGate
import org.evensteven.phone.messaging.CarrierSmsSendGateway
import org.evensteven.phone.messaging.CarrierSmsSendOutcome
import org.evensteven.phone.messaging.SubscriptionRef
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.phone.sms.AndroidSmsSender
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsprovider.InboundMmsHeaders
import org.evensteven.smsprovider.InboundMmsDescriptorParser
import org.evensteven.smsprovider.InboundMmsParseResult
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsEligibilityProvider
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibility
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.smsprovider.SmsSubscriptionResolver

/** This flavor proves entry shape only. No result authorizes handling a payload. */
internal enum class EntryRefusal {
    WRONG_INTENT,
    ROLE_REQUIRED,
    UNIMPLEMENTED,
}

/** inspect() answer: the refusal plus the gate throwable when the role check itself failed. */
internal data class EntryRefusalResult(val refusal: EntryRefusal, val gateError: Throwable? = null)

internal enum class SmsRoleEntry(
    private val expectedAction: String,
    private val expectedType: String? = null,
    private val needsMessagingScheme: Boolean = false,
) {
    SMS(Telephony.Sms.Intents.SMS_DELIVER_ACTION),
    MMS(Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION, expectedType = "application/vnd.wap.mms-message"),
    COMPOSE(Intent.ACTION_SENDTO, needsMessagingScheme = true),
    RESPOND(TelephonyManager.ACTION_RESPOND_VIA_MESSAGE, needsMessagingScheme = true);

    fun matches(intent: Intent?): Boolean {
        // Fail-closed getter reads (spec B.5): a throwing getter refuses as a non-match so
        // the caller takes its wrong-action exit without a crash, mode off included.
        val action = runCatching { intent?.action }
        if (action.isFailure || action.getOrDefault(null) != expectedAction) return false
        val type = runCatching { intent?.type }
        if (type.isFailure || type.getOrDefault(null) != expectedType) return false
        return if (needsMessagingScheme) {
            val scheme = runCatching { intent?.scheme }
            if (scheme.isFailure) return false
            val s = scheme.getOrDefault(null)
            s != null && s in MESSAGING_SCHEMES
        } else {
            val data = runCatching { intent?.data }
            if (data.isFailure) return false
            data.getOrDefault(null) == null
        }
    }

    fun inspect(intent: Intent?, role: SmsRoleGate, log: (String) -> Unit = {}): EntryRefusalResult {
        if (!matches(intent)) return EntryRefusalResult(EntryRefusal.WRONG_INTENT)
        val held = try {
            role.isSmsRoleHeld()
        } catch (e: Throwable) {
            log.logSafely("GATE_EXCEPTION category=role_entry gate=${e.javaClass.simpleName}")
            return EntryRefusalResult(EntryRefusal.ROLE_REQUIRED, e)
        }
        if (held) return EntryRefusalResult(EntryRefusal.UNIMPLEMENTED)
        log.logSafely("ROLE_LOST category=role_entry")
        return EntryRefusalResult(EntryRefusal.ROLE_REQUIRED)
    }

    private companion object {
        val MESSAGING_SCHEMES = setOf("sms", "smsto", "mms", "mmsto")
    }
}

private fun Context.inspect(entry: SmsRoleEntry, intent: Intent?) {
    // No extras, recipient, provider access or notification work in this proof.
    entry.inspect(intent, AndroidSmsRoleGate(this), smsRoleLogger)
}

class MmsDeliveryEligibilityReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val mmsId = FlightSmsRxRecorder.nextMmsId()
        val deliverMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        FlightSmsRxRecorder.bindRxId(mmsId)
        FlightSmsRxRecorder.bindDeliverMono(deliverMono)
        FlightSmsRxRecorder.emit(
            org.evensteven.flightrecorder.MmsRxCode.WAP_PUSH_INTENT,
            f = FlightSmsRxRecorder.wapPushIntentFields(context, intent),
            id = mmsId,
        )
        val refusal = SmsRoleEntry.MMS.inspect(intent, org.evensteven.phone.sms.AndroidSmsRoleGate(context), smsRoleLogger)
        when (refusal.refusal) {
            EntryRefusal.WRONG_INTENT -> {
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.EXIT_NOT_WAP_PUSH,
                    f = mapOf(
                        "action" to runCatching { intent.action }.getOrDefault(null),
                        "type" to runCatching { intent.type }.getOrDefault(null),
                    ),
                    id = mmsId,
                )
                // goAsync() was never taken before the action match: close with
                // FINISHED via finishPending(null) and return (spec B.5 MMS paragraph).
                mmsFinishPending(null, intent, mmsId, deliverMono)
                return
            }
            EntryRefusal.ROLE_REQUIRED -> {
                // One terminal, then exit: no fallthrough into QUEUED/WORKER_START and no
                // second role check inside MmsLive.arrived for this delivery (spec B.5).
                val gateError = refusal.gateError
                if (gateError != null) {
                    FlightSmsRxRecorder.emit(
                        org.evensteven.flightrecorder.MmsRxCode.EXIT_GATE_EXCEPTION,
                        f = FlightSmsRxRecorder.exceptionFields(gateError).plus("category" to "role_entry"),
                        id = mmsId,
                    )
                } else {
                    FlightSmsRxRecorder.emit(
                        org.evensteven.flightrecorder.MmsRxCode.EXIT_ROLE_LOST,
                        f = mapOf("category" to "role_entry"),
                        id = mmsId,
                    )
                }
                // Same gate exit as WRONG_INTENT: no goAsync() before the role gate, so
                // close with FINISHED via finishPending(null) and return (spec B.5 MMS).
                mmsFinishPending(null, intent, mmsId, deliverMono)
                return
            }
            EntryRefusal.UNIMPLEMENTED -> Unit
        }
        // goAsync() only after the action match and the role gate, per the B.5 MMS
        // paragraph ("same idea, smaller"): every exit before it closes with FINISHED
        // via mmsFinishPending(null) before return, so the broadcast window never
        // extends past the gates (ordering as the SMS receiver, spec B.5 table).
        val pending = runCatching { goAsync() }.getOrDefault(null)
        context.logMmsDescriptorOutcome(intent)
        val app = context.applicationContext
        // Measured, after the delivery is actually queued (spec B.5 QUEUED row).
        val queued = mmsInFlight.incrementAndGet()
        FlightSmsRxRecorder.emit(
            org.evensteven.flightrecorder.MmsRxCode.QUEUED,
            f = mapOf("queue_length" to queued),
            id = mmsId,
        )
        val mmsThread = Thread {
            FlightSmsRxRecorder.bindRxId(mmsId)
            FlightSmsRxRecorder.bindDeliverMono(deliverMono)
            val waitMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.MmsRxCode.WORKER_START,
                f = mapOf("wait_in_queue_ms" to waitMs),
                id = mmsId,
            )
            try { MmsLive.arrived(app, intent) } catch (e: Throwable) {
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.EXIT_EXCEPTION,
                    f = FlightSmsRxRecorder.exceptionFields(e),
                    id = mmsId,
                )
                MmsLive.log("PUSH category=${e.javaClass.simpleName}")
            } finally {
                mmsInFlight.decrementAndGet()
                val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.FINISHED,
                    f = mapOf(
                        "total_ms" to totalMs,
                        "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
                    ),
                    id = mmsId,
                )
                FlightSmsRxRecorder.clearRxId()
                FlightSmsRxRecorder.clearDeliverMono()
                pending?.finish()
            }
        }
        try {
            mmsThread.start()
        } catch (e: Throwable) {
            // Thread.start failure: QUEUED is already on file, so close this delivery with a
            // terminal, the FINISHED record and the in-flight cleanup (spec B.5 one terminal).
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.MmsRxCode.EXIT_EXCEPTION,
                f = FlightSmsRxRecorder.exceptionFields(e),
                id = mmsId,
            )
            mmsInFlight.decrementAndGet()
            mmsFinishPending(pending, intent, mmsId, deliverMono)
        }
        // This thread's delivery bookkeeping is done; clear so the next main-thread
        // delivery cannot inherit this id (spec B.5).
        FlightSmsRxRecorder.clearRxId()
        FlightSmsRxRecorder.clearDeliverMono()
    }

    companion object {
        val mmsInFlight = java.util.concurrent.atomic.AtomicInteger(0)
    }
}

private fun mmsFinishPending(
    pending: android.content.BroadcastReceiver.PendingResult?,
    intent: Intent,
    mmsId: String,
    deliverMono: Long,
) {
    val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
    FlightSmsRxRecorder.emit(
        org.evensteven.flightrecorder.MmsRxCode.FINISHED,
        f = mapOf(
            "total_ms" to totalMs,
            "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
        ),
        id = mmsId,
    )
    FlightSmsRxRecorder.clearRxId()
    FlightSmsRxRecorder.clearDeliverMono()
    pending?.finish()
}

/**
 * Proof-only descriptor parse after inspect. Only `intent.type` is present in
 * this proof receiver; WAP-push transaction/message/report headers are not
 * sourced from new extras, so they are passed as absent. Parts are likewise
 * unavailable here and passed as an empty list. No descriptor is persisted or
 * surfaced, and only the category is logged.
 */
private fun Context.logMmsDescriptorOutcome(intent: Intent) {
    val line = runCatching {
        val contentType = intent.type
        // Content-type is the only intent-available header in the proof receiver.
        val headers = if (contentType != null) {
            mapOf(InboundMmsHeaders.CONTENT_TYPE to contentType)
        } else {
            emptyMap()
        }
        val result = InboundMmsDescriptorParser.parse(headers, emptyList())
        when (result) {
            // Issue #42 Slice B: a convertible descriptor (sender +
            // subscription present) is delivered into the proof MMS
            // runtime. Today's bare intent never gets here: the parse
            // fails earlier (MissingTransactionId — no transaction or
            // message ids are sourced), and even a Parsed descriptor
            // without sender/subscription converts to null -> "parsed".
            // Category-only either way.
            is InboundMmsParseResult.Parsed ->
                if (ProofMmsRuntime.deliver(result.descriptor)) {
                    "MMS_DESCRIPTOR category=delivered"
                } else {
                    "MMS_DESCRIPTOR category=parsed"
                }

            else -> "MMS_DESCRIPTOR category=${result.javaClass.simpleName}"
        }
    }.getOrElse { "MMS_DESCRIPTOR category=error" }
    smsRoleLogger.logSafely(line)
}

class ComposeEligibilityActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SmsRoleEntry.COMPOSE.matches(intent)) {
            smsRoleLogger.logSafely("WRONG_INTENT category=compose")
            finish()
            return
        }
        when (AndroidSmsRoleGate(this).checkHeld("compose", smsRoleLogger)) {
            GateCheck.HELD -> Unit
            GateCheck.ROLE_LOST -> {
                smsRoleLogger.logSafely("ROLE_LOST category=compose")
                finish()
                return
            }
            GateCheck.EXCEPTION -> {
                finish()
                return
            }
        }
        val recipient = intent.data?.schemeSpecificPart?.substringBefore('?')?.trim().orEmpty()
        val body = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        if (recipient.isBlank() || body.isBlank()) {
            smsRoleLogger.logSafely("COMPOSE_INVALID category=compose")
            finish()
            return
        }
        // Send on a worker: the sender latch-waits for the carrier sent
        // broadcast, which is delivered on the main thread.
        Thread {
            val category = runComposeSend(applicationContext, recipient, body)
            smsRoleLogger.logSafely("COMPOSE_SEND category=$category")
            runOnUiThread { finish() }
        }.start()
    }
}

/**
 * One proof compose attempt through the #41 carrier stack: subscription
 * resolved by the #41 uniqueness policy (explicit selection, or the single
 * eligible candidate), gate-before-queue, never another SIM/SIP.
 * Returns a category string only (no recipient/body ever logged).
 */
private fun runComposeSend(context: Context, recipient: String, body: String): String {
    val app = context.applicationContext as? org.evensteven.phone.EvenStevenApp
        ?: return "no_app"
    val gate = AndroidSmsRoleGate(context)
    // Candidates are rebuilt fresh at each gate reading: bindings from the
    // inventory snapshot, enabled/smsCapable derived from the LIVE active
    // subscription set (a disabled SIM must never pass as eligible; a lookup
    // failure fails closed to an empty set).
    fun candidatesNow(): List<SmsSubscriptionCandidate> {
        val activeSubIds = runCatching {
            SubscriptionManager.from(context).activeSubscriptionInfoList
                ?.map { it.subscriptionId }?.toSet()
        }.getOrNull().orEmpty()
        return app.simRepository.inventory.value.bindings.mapNotNull { binding ->
            binding.subscriptionId?.takeIf { it >= 0 }?.let { subId ->
                SmsSubscriptionCandidate(
                    subId, binding.descriptor.slotIndex,
                    smsCapable = subId in activeSubIds, enabled = subId in activeSubIds,
                )
            }
        }.distinctBy { it.subscriptionId }
    }
    // Resolution follows the #41 policy decide() exactly: an explicit
    // selection must still match (stale selection retained, never moved),
    // while no selection with exactly one eligible candidate is usable.
    val selectedSubId = app.simRepository.inventory.value.bindings
        .firstOrNull { it.descriptor.id == app.settingsRepository.current.selectedLineId }
        ?.subscriptionId?.takeIf { it >= 0 }
    val chosen = when (val decision = SmsSubscriptionEligibility.decide(
        candidatesNow(), selectedSubId, gate.isSmsRoleHeld(),
    )) {
        is SmsSubscriptionEligibilityDecision.UniqueEligible -> decision.candidate
        SmsSubscriptionEligibilityDecision.NoneEligible -> return "no_subscription"
        is SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice ->
            return "ambiguous_requires_choice"
        is SmsSubscriptionEligibilityDecision.SelectionStale -> return "selection_stale"
        is SmsSubscriptionEligibilityDecision.NotReady -> return "not_ready"
    }
    val chosenSub = chosen.subscriptionId
    val ref = SubscriptionRef(chosenSub, chosen.slotIndex)
    val dispatcherRef = AtomicReference<OutgoingSmsDispatcher?>(null)
    val sender = AndroidSmsSender(
        context, chosenSub, recipient,
        onDelivered = { partId -> dispatcherRef.get()?.onDeliveryReport(partId) },
        onSentReport = { partId -> dispatcherRef.get()?.onSentReport(partId) },
        onSentRefusedReport = { partId -> dispatcherRef.get()?.onSentRefusedReport(partId) },
        onDeliveryFailedReport = { partId -> dispatcherRef.get()?.onDeliveryFailedReport(partId) },
        onLateDeliveredReport = { partId -> dispatcherRef.get()?.onDeliveryReport(partId) },
        log = smsRoleLogger,
    )
    val dispatcher = OutgoingSmsDispatcher(
        SmsSubscriptionResolver { id -> if (id == chosenSub) sender else null },
        SmsEligibilityProvider { if (gate.isSmsRoleHeld()) SmsEligibility.READY else SmsEligibility.NOT_HELD },
    )
    dispatcherRef.set(dispatcher)
    val gateway = CarrierSmsSendGateway(
        dispatcher,
        resolveSubscriptionId = { it.subscriptionId },
        selectionGate = { gated ->
            SmsSubscriptionEligibility.decide(candidatesNow(), gated.subscriptionId, gate.isSmsRoleHeld())
        },
    )
    val manager = AndroidSmsSender.smsManagerFor(context, chosenSub)
        ?: run { sender.close(); return "no_sms_manager" }
    val parts = runCatching { manager.divideMessage(body) }.getOrNull()
        ?.takeIf { it.isNotEmpty() }
        ?: run { sender.close(); return "divide_failed" }
    val messageId = UUID.randomUUID().toString()
    when (val queued = gateway.queueMessage(ref, messageId, parts)) {
        is CarrierSmsSendGate.Dispatch -> Unit
        CarrierSmsSendGate.SubscriptionLost -> {
            sender.close()
            return "subscription_lost"
        }
        is CarrierSmsSendGate.NotEligible -> {
            sender.close()
            return "not_eligible"
        }
        is CarrierSmsSendGate.Failed -> {
            sender.close()
            return "gate_failed"
        }
    }
    val outcome = gateway.sendMessage(ref, messageId)
    // Keep the callback receiver registered briefly so delivery reports
    // land on the dispatcher; proof-scoped lifetime, then close.
    Thread {
        runCatching { Thread.sleep(10_000) }
        sender.close()
    }.apply { isDaemon = true }.start()
    return when (outcome) {
        is CarrierSmsSendOutcome.Attempted -> "attempted_${outcome.rollup.name.lowercase()}"
        is CarrierSmsSendOutcome.Blocked -> "blocked"
    }
}

class RespondEligibilityService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        inspect(SmsRoleEntry.RESPOND, intent)
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
