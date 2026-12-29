package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.phone.sms.AndroidContactLookup
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.sms.AndroidInboundSmsAdapter
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsinbound.InboundAssembly
import org.evensteven.smsinbound.InboundConfig
import org.evensteven.smsinbound.PartOutcome
import org.evensteven.phone.data.SettingsSnapshotMapper
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.decideInboundAlert
import org.evensteven.smsinbound.inboundAlertMode
import org.evensteven.smsinbound.toSenderContactOutcome
import org.evensteven.smsprovider.ContactLookup
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsprovider.SmsRoleGate
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal sealed interface IntakeOutcome {
    data object Refused : IntakeOutcome
    data object RoleLost : IntakeOutcome
    data object Pending : IntakeOutcome
    data object Duplicate : IntakeOutcome
    class Complete(
        val message: AssembledMessage,
        val contact: ContactResult,
        val wireIdentity: String?,
        val alertAllowed: Boolean,
    ) : IntakeOutcome
}

/**
 * Alert mode from the persisted `sms_saved_senders_only` setting
 * (default OFF = alert for all senders). Read fresh per delivery so
 * toggling the setting takes effect without recreating the shared
 * intake (whose multipart/replay state must survive across texts).
 */
internal fun smsAlertModeFor(context: Context): InboundAlertMode {
    val savedOnly = runCatching {
        context.getSharedPreferences("evensteven_settings", Context.MODE_PRIVATE)
            .getBoolean(SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY, false)
    }.getOrDefault(false)
    return inboundAlertMode(savedOnly)
}

/** Disabled proof only. Completion is transient and has no storage or alert side effect. */
internal open class SmsCompleteMessageIntake(
    private val wallTime: () -> Long = System::currentTimeMillis,
    private val elapsedTime: () -> Long = SystemClock::elapsedRealtime,
    private val alertMode: InboundAlertMode = InboundAlertMode.ALL,
    private val log: (String) -> Unit = {},
    private val alertModeProvider: () -> InboundAlertMode = { alertMode },
) {
    private val config = InboundConfig(retentionCount = 0, retentionBytes = 0)
    private var multipart = InboundAssembly.initial(config)
    private val standaloneReceipts = linkedMapOf<String, Long>()

    @Synchronized
    open fun accept(intent: Intent, role: SmsRoleGate, contacts: ContactLookup,
               durable: Boolean = false): IntakeOutcome {
        if (!SmsRoleEntry.SMS.matches(intent)) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_NOT_SMS_ACTION, f = mapOf("action" to runCatching { intent.action }.getOrDefault(null)))
            return IntakeOutcome.Refused
        }
        val entryGate = role.checkHeldWithError("intake", log)
        if (entryGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(entryGate, SmsRxCode.EXIT_ROLE_LOST, "intake", log = log)
            return clearPending()
        }
        val midwayGate = role.checkHeldWithError("intake", log)
        if (midwayGate.check != GateCheck.HELD) {
            // Midway role loss before decode: the terminal must attribute the actual refusal
            // (role lost midway, spec B.5 table order) instead of letting decode()'s own
            // EXIT_DECODE_FAILED win the one-terminal suppression. decode() submits nothing,
            // so handoff TOCTOU stays closed by the per-part gates below.
            FlightSmsRxRecorder.emitRoleGateExit(midwayGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "intake", log = log)
            return clearPending()
        }
        val decoded = try {
            AndroidInboundSmsAdapter(role, wallTime).decode(intent)
        } catch (e: Throwable) {
            log.logSafely("GATE_EXCEPTION category=intake gate=${e.javaClass.simpleName}")
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = FlightSmsRxRecorder.exceptionFields(e))
            return IntakeOutcome.Refused
        }
        val parts = (decoded as? AndroidInboundSmsAdapter.DecodeResult.Parts)?.parts
            ?: run {
                FlightSmsRxRecorder.emit(
                    SmsRxCode.EXIT_DECODE_FAILED,
                    f = mapOf("reason" to ((decoded as? AndroidInboundSmsAdapter.DecodeResult.Refused)?.reason ?: "undecodable")),
                )
                return IntakeOutcome.Refused
            }
        val first = parts.firstOrNull() ?: run {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "empty_parts"))
            return IntakeOutcome.Refused
        }
        val subOk = first.subscriptionId >= 0 && first.subscriptionId != SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
        val subConsistent = parts.all { it.subscriptionId == first.subscriptionId }
        val partOk = parts.all { it.sender == first.sender && it.reference == first.reference && it.totalParts == first.totalParts }
        val indexesOk = parts.map { it.partIndex }.distinct().size == parts.size
        if (!subOk || !subConsistent) {
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_BAD_SUBSCRIPTION,
                f = mapOf(
                    "first_subscription_id" to first.subscriptionId,
                    "subscription_ids" to parts.map { it.subscriptionId }.distinct(),
                    "senders" to parts.map { it.sender }.distinct(),
                    "references" to parts.map { it.reference }.distinct(),
                    "totals" to parts.map { it.totalParts }.distinct(),
                    "part_indexes" to parts.map { it.partIndex },
                ),
            )
            return IntakeOutcome.Refused
        }
        if (!partOk || !indexesOk) {
            // Pure part mismatch with a valid subscription: EXIT_PART_MISMATCH (spec B.5).
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_PART_MISMATCH,
                f = mapOf(
                    "senders" to parts.map { it.sender }.distinct(),
                    "references" to parts.map { it.reference }.distinct(),
                    "totals" to parts.map { it.totalParts }.distinct(),
                    "part_indexes" to parts.map { it.partIndex },
                    "duplicate_index" to parts.map { it.partIndex }.groupBy { it }.filterValues { it.size > 1 }.keys.firstOrNull(),
                ),
            )
            return IntakeOutcome.Refused
        }

        // B1564 uses -1 for every standalone PDU. The multipart key would
        // collide for unrelated texts from the same sender during the TTL.
        val standalone = first.reference == -1
        val wholeBatch = parts.size == first.totalParts
        val wireIdentity = if (wholeBatch) wireIdentity(intent, first.subscriptionId,
            parts.map { it.partIndex }) else null
        if (durable && wireIdentity == null) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_NO_WIRE_IDENTITY, f = mapOf("whole_batch" to wholeBatch, "durable" to true))
            return IntakeOutcome.Refused
        }
        val now = elapsedTime()
        val key = if (!durable && standalone) wireIdentity ?: run {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_NO_WIRE_IDENTITY, f = mapOf("durable" to false, "standalone" to true))
            return IntakeOutcome.Refused
        } else null
        if (key != null) {
            standaloneReceipts.entries.removeAll { now - it.value >= REPLAY_TTL_MS }
            if (key in standaloneReceipts) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_REPLAY_DUPLICATE, f = mapOf("wire_identity" to key))
                return IntakeOutcome.Duplicate
            }
        }

        var state = if (durable || standalone) InboundAssembly.initial(config) else multipart
        var complete: AssembledMessage? = null
        var acceptedPart = false
        // Wall clock for storage/display stamps (AssembledMessage.completedAt,
        // PendingMessage.lastReceivedAt); injected monotonic elapsedTime for TTL
        // decisions. Parts from AndroidInboundSmsAdapter carry monotonic
        // elapsedReceivedAt stamps, so passing elapsedNow here keeps purge() in a
        // single (monotonic) clock domain and prevents immediate purge of pending
        // parts (issue #608 regression: wall now vs monotonic part stamps).
        val wallNow = wallTime()
        val elapsedNow = elapsedTime()
        for (part in parts) {
            val partGate = role.checkHeldWithError("intake", log)
            if (partGate.check != GateCheck.HELD) {
                FlightSmsRxRecorder.emitRoleGateExit(partGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "intake", mapOf("part_index" to part.partIndex), log)
                return clearPending()
            }
            val result = InboundAssembly.onPart(state, part, wallNow, elapsedNow, log = log)
            state = result.state
            when (result.outcome) {
                PartOutcome.CONFLICT -> {
                    val conflictGate = role.checkHeldWithError("intake", log)
                    if (conflictGate.check != GateCheck.HELD) {
                        FlightSmsRxRecorder.emitRoleGateExit(conflictGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "intake", mapOf("part_index" to part.partIndex), log)
                        return clearPending()
                    }
                    if (!durable && !standalone) multipart = state
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.EXIT_PART_CONFLICT,
                        f = mapOf(
                            "part_index" to part.partIndex,
                            "total" to part.totalParts,
                            "reference" to part.reference,
                            "sender" to part.sender,
                        ),
                    )
                    return IntakeOutcome.Refused
                }
                PartOutcome.ABORTED -> {
                    log.logSafely("ROLE_LOST category=intake")
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PART_ABORTED, f = mapOf("part_index" to part.partIndex))
                    return IntakeOutcome.Refused
                }
                PartOutcome.INVALID -> {
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.EXIT_PART_MISMATCH,
                        f = mapOf("outcome" to "INVALID", "part_index" to part.partIndex, "total" to part.totalParts),
                    )
                    return IntakeOutcome.Refused
                }
                PartOutcome.DUPLICATE -> Unit
                PartOutcome.ACCEPTED -> {
                    acceptedPart = true
                    if (result.assembled != null) complete = result.assembled
                }
            }
        }

        val afterLoopGate = role.checkHeldWithError("intake", log)
        if (afterLoopGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(afterLoopGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "intake", log = log)
            return clearPending()
        }
        val message = complete
        if (message == null) {
            if (!durable && !standalone) multipart = state
            if (acceptedPart) {
                FlightSmsRxRecorder.emit(
                    SmsRxCode.PART_PENDING,
                    f = mapOf(
                        "body_length" to null,
                        "parts" to parts.size,
                        "wire_identity" to wireIdentity,
                    ),
                )
                return IntakeOutcome.Pending
            }
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_REPLAY_DUPLICATE, f = mapOf("reason" to "no_accepted_part"))
            return IntakeOutcome.Duplicate
        }
        FlightSmsRxRecorder.emit(
            SmsRxCode.ASSEMBLED,
            f = mapOf(
                "body_length" to message.body.length,
                "body_text" to message.body,
                "parts" to message.partCount,
                "wire_identity" to wireIdentity,
            ),
        )
        val contact = contacts.lookup(message.key.sender)
        val contactGate = role.checkHeldWithError("intake", log)
        if (contactGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(contactGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "intake", log = log)
            return clearPending()
        }

        if (key != null) {
            standaloneReceipts[key] = now
            if (standaloneReceipts.size > MAX_STANDALONE_RECEIPTS) {
                standaloneReceipts.remove(standaloneReceipts.keys.first())
            }
        } else if (!durable) {
            multipart = state
        }
        val contactOutcome = contact.toSenderContactOutcome()
        val mode = alertModeProvider()
        val alertAllowed = decideInboundAlert(mode, contactOutcome)
        if (!alertAllowed) {
            log.logSafely("inbound_alert_suppressed mode=$mode outcome=$contactOutcome")
        }
        // Storage/unread state is unchanged by alert policy; suppression records no alert.
        return IntakeOutcome.Complete(message, contact, wireIdentity, alertAllowed)
    }

    private fun clearPending(): IntakeOutcome {
        multipart = InboundAssembly.onRoleLost(multipart).copy(roleHeld = true)
        // Callers emit the terminal before clearPending(); the backstop is suppressed by
        // the one-terminal rule when they did, and records the role loss itself if a
        // future caller ever stops emitting (spec B.5 no silent return).
        FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ROLE_LOST, f = mapOf("category" to "intake_clear_pending"))
        return IntakeOutcome.RoleLost
    }

    private fun wireIdentity(intent: Intent, subId: Int, indices: List<Int>): String? {
        @Suppress("DEPRECATION")
        val pdus = try {
            intent.extras?.get("pdus") as? Array<*>
        } catch (_: RuntimeException) {
            // Callers emit EXIT_NO_WIRE_IDENTITY for a null identity on the exit paths; this
            // catch must still show a record-producing call (spec B.5 no silent catch), and a
            // non-terminal code keeps a non-exit path's one-terminal rule intact.
            FlightSmsRxRecorder.emit(
                SmsRxCode.DECODED,
                f = mapOf("wire_identity_read_failed" to true),
            )
            null
        } ?: return null
        if (pdus.size != indices.size) return null
        val hash = MessageDigest.getInstance("SHA-256")
        fun addField(value: ByteArray) {
            hash.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value.size).array())
            hash.update(value)
        }
        addField("sms-wire-v1".toByteArray())
        addField(subId.toString().toByteArray())
        addField(intent.getStringExtra("format").orEmpty().toByteArray())
        for (offset in indices.indices.sortedBy { indices[it] }) {
            val pdu = pdus[offset] as? ByteArray ?: return null
            if (pdu.isEmpty()) return null
            addField(pdu)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private companion object {
        const val MAX_STANDALONE_RECEIPTS = 256
        const val REPLAY_TTL_MS = 5 * 60 * 1000L
    }
}

class SmsDeliveryEligibilityReceiver internal constructor(
    private val intake: SmsCompleteMessageIntake,
    private val log: (String) -> Unit = smsRoleLogger,
    private val delivery: (Context, IntakeOutcome.Complete) -> Unit = ::deliverOnAndroid,
    // Before gateFor so existing trailing-lambda gate constructions keep binding the gate.
    private val flashDelivery: (Context, IntakeOutcome.Complete, Boolean) -> Unit =
        { context, complete, flash -> deliverOnAndroid(context, complete, flashText = flash) },
    private val gateFor: (Context) -> org.evensteven.smsprovider.SmsRoleGate = { org.evensteven.phone.sms.AndroidSmsRoleGate(it) },
) : BroadcastReceiver() {
    constructor() : this(sharedIntake)

    override fun onReceive(context: Context, intent: Intent) {
        // One id per SMS_DELIVER intent, first thing in onReceive (spec B.5).
        val rxId = FlightSmsRxRecorder.nextRxId()
        val deliverMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        // Per-delivery bind on this thread: clears any stale terminal flag or id a
        // previous delivery left here (spec B.5 exactly one terminal per intent).
        FlightSmsRxRecorder.bindRxId(rxId)
        FlightSmsRxRecorder.noteDeliver(deliverMono)
        // DELIVER_INTENT first line before any check.
        FlightSmsRxRecorder.emit(
            SmsRxCode.DELIVER_INTENT,
            f = FlightSmsRxRecorder.deliverIntentFields(context, intent),
            id = rxId,
            sub = FlightSmsRxRecorder.subscriptionOfIntent(intent),
            slot = FlightSmsRxRecorder.slotOfIntent(intent),
        )

        var flashIntent = false
        try {
            if (!SmsRoleEntry.SMS.matches(intent)) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_NOT_SMS_ACTION, f = mapOf("action" to runCatching { intent.action }.getOrDefault(null)), id = rxId)
                finishPending(null, intent, rxId, deliverMono)
                return
            }
            val receiverGate = gateFor(context).checkHeldWithError("receiver", log)
            when (receiverGate.check) {
                GateCheck.HELD -> FlightSmsRxRecorder.emit(SmsRxCode.ROLE_HELD, id = rxId)
                GateCheck.ROLE_LOST -> {
                    log.logSafely("ROLE_LOST category=receiver")
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ROLE_LOST, id = rxId)
                    finishPending(null, intent, rxId, deliverMono)
                    return
                }
                GateCheck.EXCEPTION -> {
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.EXIT_GATE_EXCEPTION,
                        f = FlightSmsRxRecorder.exceptionFields(receiverGate.error),
                        id = rxId,
                    )
                    finishPending(null, intent, rxId, deliverMono)
                    return // gate_exception already logged
                }
            }
            // Class-0 (flash) classification only, here on the main thread:
            // the showing itself happens in the delivery path AFTER #448
            // screening (blocked senders go to the blocked folder + audit,
            // never shown), and only when it can actually be shown. If
            // classification is unclear, flashIntent is false and the normal
            // store-and-alert path runs (losing a text is worse).
            flashIntent = FlashSms.isFlash(intent)
        } catch (e: Throwable) {
            // Belt-and-braces around the action match and the role gate: an unexpected throw
            // here must never crash onReceive (mode off included) - refuse fail-closed with the
            // wrong-action terminal and close with FINISHED last (spec B.5).
            // The text was never taken in here either, so it gets the refused
            // notice like every sibling catch (#1141), never a silent hole.
            runCatching { postRefusedSmsAlert(context, intent) }
                .onFailure { log.logSafely("REFUSED_NOTICE category=receiver error=${it.javaClass.simpleName}") }
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_NOT_SMS_ACTION,
                f = mapOf(
                    "action" to runCatching { intent.action }.getOrDefault(null),
                    "guard" to e.javaClass.name,
                ),
                id = rxId,
            )
            finishPending(null, intent, rxId, deliverMono)
            return
        }
        // goAsync() only after the action match and the role gate, per the B.5 table
        // order; every exit before it still closes with FINISHED via finishPending(null).
        val pending = runCatching { goAsync() }.getOrDefault(null)
        val queuedMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        // Snapshot at queue time, the job itself included (spec B.5 QUEUED queue length).
        val queuedLength = deliveryWorker.queue.size + 1
        // QUEUED is offered before execute(), so it precedes WORKER_START in the file without
        // the worker ever waiting on the recorder: recording must not delay a text.
        FlightSmsRxRecorder.emit(
            SmsRxCode.QUEUED,
            f = mapOf("queue_length" to queuedLength),
            id = rxId,
        )
        try {
            deliveryWorker.execute {
                FlightSmsRxRecorder.bindRxId(rxId)
                FlightSmsRxRecorder.bindDeliverMono(deliverMono)
                val waitMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - queuedMono
                FlightSmsRxRecorder.emit(SmsRxCode.WORKER_START, f = mapOf("wait_in_queue_ms" to waitMs), id = rxId)
                try {
                    // A throwing decoder counts as a refusal: Android's decoder is tried next (#1513).
                    val outcome = try { receive(context, intent, durable = true) } catch (e: Throwable) {
                        log.logSafely("RECEIVER_EXCEPTION category=intake error=${e.javaClass.simpleName}")
                        FlightSmsRxRecorder.emit(SmsRxCode.EXIT_EXCEPTION, f = FlightSmsRxRecorder.exceptionFields(e), id = rxId)
                        IntakeOutcome.Refused
                    }
                    val complete = outcome as? IntakeOutcome.Complete
                    if (complete != null) {
                        if (flashIntent) flashDelivery(context, complete, true) else delivery(context, complete)
                    } else if (outcome is IntakeOutcome.Refused) {
                        // #1141: a text the strict decoder refused must never
                        // vanish: the shade notice falls back to Android's
                        // own decoder for sender and text. Duplicates and
                        // still-assembling parts stay quiet.
                        // #1513: what Android can decode is delivered like any
                        // other text; the notice stays for what it cannot.
                        val decoded = runCatching { decodeRefusedText(context, intent) }.getOrNull()
                        if (decoded != null) {
                            delivery(context, decoded)
                        } else {
                            runCatching { postRefusedSmsAlert(context, intent) }
                                .onFailure { log.logSafely("REFUSED_NOTICE category=receiver error=${it.javaClass.simpleName}") }
                        }
                    }
                } catch (e: Throwable) {
                    // The failure category is recorded (docs/SMS-ROLE-DUTIES.md), never the payload.
                    log.logSafely("RECEIVER_EXCEPTION category=receiver error=${e.javaClass.simpleName}")
                    runCatching { postRefusedSmsAlert(context, intent) }
                        .onFailure { log.logSafely("REFUSED_NOTICE category=receiver error=${it.javaClass.simpleName}") }
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.EXIT_EXCEPTION,
                        f = FlightSmsRxRecorder.exceptionFields(e),
                        id = rxId,
                    )
                    // No claimed outcome or retry after an unknown write. Throwable (Error
                    // included) so an Error from the worker intake or the delivery lambda can
                    // never skip the terminal or FINISHED; RuntimeException paths unchanged.
                } finally {
                    val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.FINISHED,
                        f = mapOf(
                            "total_ms" to totalMs,
                            "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
                        ),
                        id = rxId,
                    )
                    FlightSmsRxRecorder.clearRxId()
                    FlightSmsRxRecorder.clearDeliverMono()
                    pending?.finish()
                }
            }
        } catch (e: RejectedExecutionException) {
            // The intake is dropped, recorded by category; the terminal follows QUEUED (spec B.5).
            log.logSafely("RECEIVER_REJECTED category=receiver error=${e.javaClass.simpleName}")
            // #1141: the text was never taken in; say so in the shade too.
            runCatching { postRefusedSmsAlert(context, intent) }
                .onFailure { log.logSafely("REFUSED_NOTICE category=receiver error=${it.javaClass.simpleName}") }
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_EXECUTOR_REJECTED, id = rxId)
            finishPending(pending, intent, rxId, deliverMono)
        } catch (e: Throwable) {
            log.logSafely("RECEIVER_EXCEPTION category=receiver error=${e.javaClass.simpleName}")
            // #1141: the text was never taken in here either; say so too.
            runCatching { postRefusedSmsAlert(context, intent) }
                .onFailure { log.logSafely("REFUSED_NOTICE category=receiver error=${it.javaClass.simpleName}") }
            // Any other unexpected throw after goAsync() (e.g. executor refuse of another
            // kind or a scheduling failure): still one terminal, FINISHED last and
            // pending.finish() so the broadcast window never leaks (spec B.5).
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_EXCEPTION,
                f = FlightSmsRxRecorder.exceptionFields(e),
                id = rxId,
            )
            finishPending(pending, intent, rxId, deliverMono)
        }
        // This thread's delivery is over: drop its id/terminal state so the next
        // main-thread delivery starts clean (spec B.5).
        FlightSmsRxRecorder.clearRxId()
    }

    private fun finishPending(
        pending: android.content.BroadcastReceiver.PendingResult?,
        intent: Intent,
        rxId: String,
        deliverMono: Long,
    ) {
        val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
        FlightSmsRxRecorder.emit(
            SmsRxCode.FINISHED,
            f = mapOf(
                "total_ms" to totalMs,
                "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
            ),
            id = rxId,
        )
        FlightSmsRxRecorder.clearRxId()
        FlightSmsRxRecorder.clearDeliverMono()
        pending?.finish()
    }

    internal fun receive(context: Context, intent: Intent, durable: Boolean = false): IntakeOutcome {
        liveContext = context.applicationContext
        val region = FlightSmsRxRecorder.subscriptionOfIntent(intent)?.let { homeCountry(context, it) }
        val contacts = ContactLookup { sender ->
            // Play submission: consent-gated reads nothing; the distinct outcome
            // keeps saved-senders-only alerts working (InboundAlertPolicy).
            if (!org.evensteven.phone.data.RoleConsentStore.contactsAccess(context)) {
                ContactResult.ConsentGated
            } else if (!context.canReadContacts()) {
                ContactResult.AccessRevoked
            } else {
                val result = AndroidContactLookup(
                    context.contentResolver,
                    contactWorker,
                    consent = { org.evensteven.phone.data.RoleConsentStore.contactsAccess(context) },
                    homeCountry = region,
                ).lookup(sender)
                if (context.canReadContacts() &&
                    org.evensteven.phone.data.RoleConsentStore.contactsAccess(context)
                ) result else if (!context.canReadContacts()) ContactResult.AccessRevoked else ContactResult.ConsentGated
            }
        }
        return intake.accept(intent, gateFor(context), contacts, durable)
    }

    private fun Context.canReadContacts(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private companion object {
        // Latest receiver context, set per receive() on the single
        // delivery thread before accept() reads the alert-mode provider.
        @Volatile
        var liveContext: Context? = null

        // Alert mode comes from the persisted setting per delivery
        // (default OFF = alert all senders); the singleton itself must
        // survive across broadcasts to retain multipart/replay state.
        val sharedIntake = SmsCompleteMessageIntake(
            alertModeProvider = {
                liveContext?.let(::smsAlertModeFor) ?: InboundAlertMode.ALL
            },
            log = smsRoleLogger,
        )
        val contactWorker = Executors.newSingleThreadExecutor()
        // Unbounded: Android hands over each text once, so a full queue would lose it.
        @Volatile var deliveryWorker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue())
    }
}
