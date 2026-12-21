package org.evensteven.phone.sms.eligibility

import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smsprovider.ProviderIdentityException
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.SenderContactOutcome
import org.evensteven.smsinbound.decideInboundAlert
import org.evensteven.smsinbound.toSenderContactOutcome
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder

internal enum class DeliveryStatus { STORED, DUPLICATE, HELD_UNCERTAIN, ROLE_LOST }
internal data class DurableDeliveryResult(val status: DeliveryStatus, val alerted: Boolean = false)

/** One alert decision: posted, or suppressed with its single reason (spec B.5 one record per decision). */
internal sealed interface AlertOutcome {
    data object Posted : AlertOutcome
    data class Suppressed(val reason: String) : AlertOutcome
}

/**
 * A1565's durable provider acknowledgment and pre-post alert decision, keyed
 * by a wire identity. The attempt survives an uncertain provider write.
 */
internal class SqliteDeliveryJournal(private val database: SqlDatabase) {
    init {
        database.schemaTransaction {
            database.execute(
                """
                CREATE TABLE IF NOT EXISTS sms_delivery_v1 (
                    generation INTEGER PRIMARY KEY AUTOINCREMENT,
                    wire_identity TEXT NOT NULL UNIQUE,
                    received_at INTEGER NOT NULL UNIQUE,
                    attempted INTEGER NOT NULL DEFAULT 0,
                    provider_id INTEGER CHECK (provider_id > 0),
                    alert_decided INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
        }
    }

    data class Receipt(val generation: Long, val receivedAt: Long, val attempted: Boolean, val providerId: Long?)

    fun reserve(wireIdentity: String, receivedAt: Long): Receipt = database.transaction {
        // Keep DATE fixed on redelivery. Distinct PDUs decoded in the same
        // millisecond need distinguishable exact provider tuples.
        database.execute(
            """
            INSERT OR IGNORE INTO sms_delivery_v1 (wire_identity, received_at)
            SELECT ?, MAX(?, COALESCE(MAX(received_at), 0) + 1) FROM sms_delivery_v1
            """.trimIndent(), listOf(wireIdentity, receivedAt)
        )
        val row = database.query(
            "SELECT generation, received_at, attempted, provider_id FROM sms_delivery_v1 WHERE wire_identity = ?",
            listOf(wireIdentity)
        ).single()
        val receipt = Receipt(
            (row.getValue("generation") as Number).toLong(),
            (row.getValue("received_at") as Number).toLong(),
            (row.getValue("attempted") as Number).toInt() == 1,
            (row["provider_id"] as? Number)?.toLong(),
        )
        if (receipt.providerId != null) {
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_JOURNAL_DUPLICATE,
                f = mapOf(
                    "provider_id" to receipt.providerId,
                    "generation" to receipt.generation,
                    "attempted" to receipt.attempted,
                ),
            )
        } else {
            FlightSmsRxRecorder.emit(
                SmsRxCode.JOURNAL_RESERVED,
                f = mapOf(
                    "generation" to receipt.generation,
                    "attempted" to receipt.attempted,
                    "provider_id" to receipt.providerId,
                    "wire_identity" to wireIdentity,
                ),
            )
        }
        receipt
    }

    fun beginAttempt(wireIdentity: String): Boolean = database.transaction {
        database.execute(
            "UPDATE sms_delivery_v1 SET attempted = 1 WHERE wire_identity = ? AND attempted = 0",
            listOf(wireIdentity)
        ) == 1
    }

    enum class Acknowledgment { DUPLICATE, SUPPRESSED, EVALUATE_ALERT }

    fun suppressAlert(wireIdentity: String) = database.transaction {
        database.execute("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity = ?",
            listOf(wireIdentity))
    }

    /** Commit the ACK and consume the alert decision before external posting. */
    fun acknowledge(wireIdentity: String, providerId: Long): Acknowledgment = database.transaction {
        require(providerId > 0)
        val receipt = database.query(
            "SELECT alert_decided FROM sms_delivery_v1 WHERE wire_identity = ?",
            listOf(wireIdentity)
        ).single()
        val changed = database.execute(
            """
            UPDATE sms_delivery_v1 SET provider_id = ?, alert_decided = 1
            WHERE wire_identity = ? AND attempted = 1 AND provider_id IS NULL
            """.trimIndent(), listOf(providerId, wireIdentity)
        )
        when {
            changed == 0 -> Acknowledgment.DUPLICATE
            (receipt.getValue("alert_decided") as Number).toInt() == 1 -> Acknowledgment.SUPPRESSED
            else -> Acknowledgment.EVALUATE_ALERT
        }
    }

}

internal class DurableSmsDelivery(
    private val store: SmsStore,
    private val journal: SqliteDeliveryJournal,
    private val gateway: SmsProviderGateway,
    private val role: SmsRoleGate,
    private val log: (String) -> Unit = {},
    // alertMode precedes postSavedAlert so trailing-lambda call sites keep
    // binding the lambda to postSavedAlert.
    private val alertMode: InboundAlertMode = InboundAlertMode.ALL,
    private val postSavedAlert: (String) -> AlertOutcome,
) {
    fun deliver(complete: IntakeOutcome.Complete): DurableDeliveryResult {
        val entryGate = role.checkHeldWithError("delivery", log)
        if (entryGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(entryGate, SmsRxCode.EXIT_ROLE_LOST, "delivery", log = log)
            return roleLost(null)
        }
        val identity = complete.wireIdentity ?: run {
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_HELD_UNCERTAIN,
                f = mapOf(
                    "reason" to "no_wire_identity",
                    "provider_id" to null,
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ),
            )
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
        val assembled = complete.message
        val receipt = journal.reserve(identity, assembled.completedAt.coerceAtLeast(1))
        if (receipt.providerId != null) {
            // reserve() already emitted EXIT_JOURNAL_DUPLICATE; the backstop is suppressed by
            // the one-terminal rule when it did (spec B.5 no silent return).
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_JOURNAL_DUPLICATE,
                f = mapOf("provider_id" to receipt.providerId),
            )
            return DurableDeliveryResult(DeliveryStatus.DUPLICATE)
        }
        val message = StoredMessage(
            assembled.key.subscriptionId, assembled.key.sender, assembled.key.reference,
            assembled.body, receipt.receivedAt, receipt.generation,
        )
        val saveResult = store.saveAssembled(
            message, CompletedMarker(message.subscriptionId, message.sender, message.reference,
                message.generation, receipt.receivedAt)
        )
        FlightSmsRxRecorder.emit(
            SmsRxCode.APP_STORE_SAVED,
            f = mapOf(
                "row_key" to mapOf(
                    "subscription_id" to message.subscriptionId,
                    "sender" to message.sender,
                    "reference" to message.reference,
                    "generation" to message.generation,
                ),
                "result" to saveResult.toString(),
            ),
        )

        val verifiedId = try {
            val preFindGate = roleGateNow()
            if (preFindGate.check != GateCheck.HELD) {
                FlightSmsRxRecorder.emitRoleGateExit(preFindGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                return roleLost(identity)
            }
            val existing = gateway.findProviderId(message)
            when {
                // A claimed attempt may have committed before its acknowledgment.
                receipt.attempted -> existing
                // On the initial attempt, an existing row is not ours to adopt.
                existing != null -> {
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_ROW_EXISTS, f = mapOf("provider_row_id" to existing))
                    null
                }
                else -> {
                    val preBeginGate = roleGateNow()
                    if (preBeginGate.check != GateCheck.HELD) {
                        FlightSmsRxRecorder.emitRoleGateExit(preBeginGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                        return roleLost(identity)
                    }
                    if (!journal.beginAttempt(identity)) {
                        FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ATTEMPT_REFUSED, f = mapOf("wire_identity" to identity))
                        null
                    } else {
                        val postBeginGate = roleGateNow()
                        if (postBeginGate.check != GateCheck.HELD) {
                            FlightSmsRxRecorder.emitRoleGateExit(postBeginGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                            return roleLost(identity)
                        }
                        val inserted = gateway.insert(message)
                        when (inserted) {
                            is ProviderInsert.Inserted -> inserted.providerId
                            is ProviderInsert.Duplicate -> {
                                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_ROW_EXISTS, f = mapOf("reason" to "duplicate"))
                                null
                            }
                            is ProviderInsert.Failed -> {
                                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_INSERT_FAILED, f = mapOf("reason" to inserted.reason))
                                null
                            }
                        }
                    }
                }
            }
        } catch (e: SecurityException) {
            log.logSafely("GATE_EXCEPTION category=delivery gate=${e.javaClass.simpleName}")
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_SECURITY_EXCEPTION, f = FlightSmsRxRecorder.exceptionFields(e))
            return roleLost(identity, logRoleLost = false)
        } catch (e: ProviderIdentityException) {
            log.logSafely("GATE_EXCEPTION category=delivery gate=${e.javaClass.simpleName}")
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_IDENTITY, f = FlightSmsRxRecorder.exceptionFields(e))
            null
        }
        val afterInsertGate = roleGateNow()
        if (afterInsertGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(afterInsertGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
            return roleLost(identity)
        }
        if (verifiedId == null || verifiedId <= 0) {
            // Every early return gets its own terminal code (spec B.5). Paths that
            // already emitted a terminal get none extra: emit() suppresses a second
            // terminal on this delivery.
            val reason = when {
                receipt.attempted && verifiedId == null -> "attempted_find_null"
                verifiedId != null && verifiedId <= 0 -> "inserted_id_invalid"
                else -> "no_provider_row"
            }
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_HELD_UNCERTAIN,
                f = mapOf(
                    "reason" to reason,
                    "provider_id" to verifiedId,
                    "wire_identity" to identity,
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ),
            )
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
        FlightSmsRxRecorder.emit(
            SmsRxCode.PROVIDER_INSERTED,
            f = mapOf("provider_row_id" to verifiedId),
        )
        val acknowledgment = journal.acknowledge(identity, verifiedId)
        if (acknowledgment == SqliteDeliveryJournal.Acknowledgment.DUPLICATE) {
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_ACK_DUPLICATE,
                f = mapOf(
                    "provider_id" to verifiedId,
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ),
            )
            return DurableDeliveryResult(DeliveryStatus.DUPLICATE)
        }

        val contactOutcome = complete.contact.toSenderContactOutcome()
        val allowedByPolicy = complete.alertAllowed && decideInboundAlert(alertMode, contactOutcome)
        // Exactly one ALERT_SUPPRESSED (or ALERT_POSTED) per decision (spec B.5).
        var suppressReason: String? = null
        if (acknowledgment == SqliteDeliveryJournal.Acknowledgment.SUPPRESSED) {
            suppressReason = "duplicate"
        } else if (!allowedByPolicy) {
            log.logSafely("inbound_alert_suppressed mode=$alertMode outcome=$contactOutcome")
            suppressReason = policySuppressReason(alertMode, contactOutcome)
        }
        var alerted = false
        if (acknowledgment == SqliteDeliveryJournal.Acknowledgment.EVALUATE_ALERT && allowedByPolicy) {
            val alertGate = roleGateNow()
            suppressReason = when {
                alertGate.check == GateCheck.EXCEPTION -> "gate_exception"
                alertGate.check != GateCheck.HELD -> "role_lost"
                else -> null
            }
            if (suppressReason == null) {
                val outcome = try {
                    postSavedAlert(identity)
                } catch (e: RuntimeException) {
                    // The message is stored, but the user-facing alert failed:
                    // record the category so the silent alert loss is diagnosable.
                    log.logSafely("ALERT_FAILED category=delivery error=${e.javaClass.simpleName}")
                    // The single ALERT_SUPPRESSED below carries the reason; this catch keeps a
                    // record-producing call so a silent hole cannot hide in it (spec B.5). A
                    // non-terminal code keeps the one-terminal rule intact for STORED.
                    FlightSmsRxRecorder.emit(
                        SmsRxCode.DECODED,
                        f = mapOf("alert_post_failed" to true, "exception" to e.javaClass.name),
                    )
                    AlertOutcome.Suppressed("alert_post_failed")
                }
                when (outcome) {
                    AlertOutcome.Posted -> {
                        FlightSmsRxRecorder.emit(SmsRxCode.ALERT_POSTED)
                        alerted = true
                    }
                    is AlertOutcome.Suppressed -> suppressReason = outcome.reason
                }
            }
        }
        if (!alerted && suppressReason != null) {
            FlightSmsRxRecorder.emit(
                SmsRxCode.ALERT_SUPPRESSED,
                f = mapOf("reason" to suppressReason),
            )
        }

        FlightSmsRxRecorder.emit(
            SmsRxCode.STORED,
            f = mapOf(
                "provider_id" to verifiedId,
                "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                "alerted" to alerted,
            ),
        )
        return DurableDeliveryResult(DeliveryStatus.STORED, alerted)
    }

    private fun policySuppressReason(alertMode: InboundAlertMode, contactOutcome: SenderContactOutcome): String =
        when {
            alertMode == InboundAlertMode.SAVED_SENDERS_ONLY && contactOutcome != SenderContactOutcome.SAVED ->
                "saved_senders_only"
            else -> "policy"
        }

    /** One role check with its error, for the gate-exit records (spec B.5). */
    private fun roleGateNow(): GateCheckResult = role.checkHeldWithError("delivery", log)

    private fun roleLost(identity: String?, logRoleLost: Boolean = false): DurableDeliveryResult {
        if (identity != null) journal.suppressAlert(identity)
        if (logRoleLost) log.logSafely("ROLE_LOST category=delivery")
        // Callers emit the terminal before roleLost(); the backstop is suppressed by the
        // one-terminal rule when they did (spec B.5 no silent return).
        FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ROLE_LOST, f = mapOf("category" to "delivery"))
        return DurableDeliveryResult(DeliveryStatus.ROLE_LOST)
    }
}

/**
 * Attribution logging only: a throwing logger must not change the result of
 * the instrumented path.
 */
internal fun ((String) -> Unit).logSafely(line: String) {
    val log = this
    runCatching { log(line) }
}

internal enum class GateCheck { HELD, ROLE_LOST, EXCEPTION }

/** checkHeld answer plus the throwable of the failed role check, for EXIT_GATE_EXCEPTION fields (spec B.5). */
internal data class GateCheckResult(val check: GateCheck, val error: Throwable? = null)

internal fun SmsRoleGate.checkHeld(category: String, log: (String) -> Unit): GateCheck = try {
    if (isSmsRoleHeld()) GateCheck.HELD else GateCheck.ROLE_LOST
} catch (e: RuntimeException) {
    log.logSafely("GATE_EXCEPTION category=$category gate=${e.javaClass.simpleName}")
    // The caller emits EXIT_GATE_EXCEPTION with its fields; this catch keeps a
    // record-producing call so a silent hole cannot hide in it (spec B.5). A
    // non-terminal code leaves the caller's terminal and its fields intact.
    FlightSmsRxRecorder.emit(
        SmsRxCode.DECODED,
        f = mapOf("gate_check_failed" to true, "category" to category, "exception" to e.javaClass.name),
    )
    GateCheck.EXCEPTION
}

internal fun SmsRoleGate.checkHeldWithError(category: String, log: (String) -> Unit): GateCheckResult = try {
    if (isSmsRoleHeld()) GateCheckResult(GateCheck.HELD) else GateCheckResult(GateCheck.ROLE_LOST)
} catch (e: RuntimeException) {
    log.logSafely("GATE_EXCEPTION category=$category gate=${e.javaClass.simpleName}")
    // The caller emits EXIT_GATE_EXCEPTION with its fields; this catch keeps a
    // record-producing call so a silent hole cannot hide in it (spec B.5). A
    // non-terminal code leaves the caller's terminal and its fields intact.
    FlightSmsRxRecorder.emit(
        SmsRxCode.DECODED,
        f = mapOf("gate_check_failed" to true, "category" to category, "exception" to e.javaClass.name),
    )
    GateCheckResult(GateCheck.EXCEPTION, e)
}
