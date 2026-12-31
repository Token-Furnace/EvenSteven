package org.evensteven.phone.sms.eligibility

import android.telephony.SubscriptionManager
import java.io.File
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
internal class SqliteDeliveryJournal(
    private val database: SqlDatabase,
    /** A held text reached Android's store after all: takes its popup and notice [heldId] away. */
    private val onHeldTextStored: (heldId: Long) -> Unit = {},
) {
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
            database.execute(
                """
                CREATE TABLE IF NOT EXISTS sms_provider_retry_v1 (
                    wire_identity TEXT PRIMARY KEY,
                    subscription_id INTEGER NOT NULL,
                    sender TEXT NOT NULL,
                    reference INTEGER NOT NULL,
                    body TEXT NOT NULL,
                    received_at INTEGER NOT NULL,
                    generation INTEGER NOT NULL
                )
                """.trimIndent()
            )
            database.execute("CREATE TABLE IF NOT EXISTS sms_discarded_v1 (wire_identity TEXT PRIMARY KEY)")
            // Texts that are in Android's store, noted together with their cleanup.
            database.execute("CREATE TABLE IF NOT EXISTS sms_stored_v1 (wire_identity TEXT PRIMARY KEY)")
            HeldTextQueue.schema(database)
        }
    }

    data class Receipt(
        val generation: Long,
        val receivedAt: Long,
        val attempted: Boolean,
        val providerId: Long?,
        /** A storage-failure notice (or role-lost suppression) was already recorded for this wire identity. */
        val alertDecided: Boolean = false,
    )

    /** One held delivery: attempt begun, no provider row, no storage notice recorded yet. */
    data class HeldRef(val wireIdentity: String, val generation: Long, val receivedAt: Long)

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
            "SELECT generation, received_at, attempted, provider_id, alert_decided FROM sms_delivery_v1 WHERE wire_identity = ?",
            listOf(wireIdentity)
        ).single()
        val receipt = Receipt(
            (row.getValue("generation") as Number).toLong(),
            (row.getValue("received_at") as Number).toLong(),
            (row.getValue("attempted") as Number).toInt() == 1,
            (row["provider_id"] as? Number)?.toLong(),
            (row["alert_decided"] as? Number)?.toInt() == 1,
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

    /** Record that a storage-failure notice was posted for this wire identity. */
    fun markAlertAnnounced(wireIdentity: String) = database.transaction {
        database.execute("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity = ?",
            listOf(wireIdentity))
    }

    /**
     * The user discarded this text: no retry and no redelivery may store it.
     * Has no transaction of its own; the caller removes the held row in the same one.
     */
    fun markDiscarded(wireIdentity: String) {
        database.execute("INSERT OR IGNORE INTO sms_discarded_v1 (wire_identity) VALUES (?)", listOf(wireIdentity))
        database.execute("UPDATE sms_delivery_v1 SET alert_decided = 1 WHERE wire_identity = ?", listOf(wireIdentity))
        database.execute("DELETE FROM sms_provider_retry_v1 WHERE wire_identity = ?", listOf(wireIdentity))
    }

    fun isDiscarded(wireIdentity: String): Boolean = database.query(
        "SELECT wire_identity FROM sms_discarded_v1 WHERE wire_identity = ?", listOf(wireIdentity),
    ).isNotEmpty()

    /** Discarded, or in Android's store: "not saved" is no longer to be shown. */
    fun isSettled(wireIdentity: String): Boolean = isDiscarded(wireIdentity) || database.query(
        "SELECT wire_identity FROM sms_stored_v1 WHERE wire_identity = ?", listOf(wireIdentity),
    ).isNotEmpty()

    fun hasRetry(wireIdentity: String): Boolean = database.query(
        "SELECT wire_identity FROM sms_provider_retry_v1 WHERE wire_identity = ?", listOf(wireIdentity),
    ).isNotEmpty()

    /**
     * Held deliveries never yet announced: attempted, no provider row, no alert decided.
     * A kill between a good insert and its acknowledgment leaves the same marks, so the
     * texts noted as stored are left out.
     */
    fun unacknowledgedHeld(): List<HeldRef> = database.query(
        "SELECT wire_identity, generation, received_at FROM sms_delivery_v1 " +
            "WHERE attempted = 1 AND provider_id IS NULL AND alert_decided = 0 AND NOT EXISTS " +
            "(SELECT 1 FROM sms_stored_v1 s WHERE s.wire_identity = sms_delivery_v1.wire_identity)"
    ).map { row ->
        HeldRef(
            wireIdentity = row.getValue("wire_identity") as String,
            generation = (row.getValue("generation") as Number).toLong(),
            receivedAt = (row.getValue("received_at") as Number).toLong(),
        )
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

    // ------------------------------------------------------------------
    // #1513 item 5: failed provider inserts retried at startup recovery.
    // ------------------------------------------------------------------

    data class RetryRef(
        val wireIdentity: String,
        val message: StoredMessage,
    )

    /** Remember one failed provider insert (idempotent per wire identity). */
    fun recordRetry(wireIdentity: String, message: StoredMessage) = database.transaction {
        database.execute(
            """
            INSERT OR REPLACE INTO sms_provider_retry_v1
                (wire_identity, subscription_id, sender, reference, body, received_at, generation)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(wireIdentity, message.subscriptionId, message.sender, message.reference,
                message.body, message.receivedAt, message.generation),
        )
    }

    /** Every failed insert still waiting for the startup retry. */
    fun pendingRetries(): List<RetryRef> = database.query(
        "SELECT wire_identity, subscription_id, sender, reference, body, received_at, generation FROM sms_provider_retry_v1 ORDER BY rowid",
    ).map { row ->
        RetryRef(
            wireIdentity = row.getValue("wire_identity") as String,
            message = StoredMessage(
                subscriptionId = (row.getValue("subscription_id") as Number).toInt(),
                sender = row.getValue("sender") as String,
                reference = (row.getValue("reference") as Number).toInt(),
                body = row.getValue("body") as String,
                receivedAt = (row.getValue("received_at") as Number).toLong(),
                generation = (row.getValue("generation") as Number).toLong(),
            ),
        )
    }

    /**
     * Forget one retry: the text is in Android's store. That is noted, and its held
     * row goes, in the same transaction. If that fails the retry stays too, and the next pass finds
     * the text in the store, adds no copy and cleans up again.
     */
    fun clearRetry(wireIdentity: String) {
        val heldId = database.transaction {
            database.execute("DELETE FROM sms_provider_retry_v1 WHERE wire_identity = ?", listOf(wireIdentity))
            database.execute("INSERT OR REPLACE INTO sms_stored_v1 (wire_identity) VALUES (?)", listOf(wireIdentity))
            HeldTextQueue.idFor(database, wireIdentity)?.also { HeldTextQueue.remove(database, it) }
        }
        for (id in listOfNotNull(heldId, unqueuedHeldId(wireIdentity))) runCatching { onHeldTextStored(id) }
    }

    /**
     * One pass over the texts still waiting for Android's store; returns how
     * many are there now. The exact row (SIM, sender, text and time) is looked
     * up first, so a kill after the insert adds no copy, and an older identical
     * text is not taken for this one.
     */
    fun retryProviderInserts(
        gateway: SmsProviderGateway,
        log: (String) -> Unit = {},
        discardMarkerDir: File? = null,
    ): Int =
        synchronized(providerInsertLock) {
            pendingRetries().count { ref ->
                if (isHeldTextDiscarded(discardMarkerDir, ref.wireIdentity)) {
                    // The discard was noted outside the database while it was down. Finish it
                    // there now and never insert the text, also if that cleanup still fails.
                    runCatching { database.transaction { markDiscarded(ref.wireIdentity) } }
                    log.logSafely("INSERT_RETRY category=discarded")
                    false
                } else runCatching {
                    val existing = gateway.findProviderId(ref.message)
                    val inserted = existing?.let { ProviderInsert.Inserted(it) } ?: gateway.insert(ref.message)
                    val stored = inserted.isInAndroidStore()
                    if (stored) {
                        clearRetry(ref.wireIdentity)
                        // A text saved by the degraded path has no journal row to acknowledge.
                        val id = (inserted as? ProviderInsert.Inserted)?.providerId
                        if (id != null) runCatching { acknowledge(ref.wireIdentity, id) }
                    }
                    stored
                }.getOrElse { log.logSafely("INSERT_RETRY category=error error=${it.javaClass.simpleName}"); false }
                    .also { stored -> if (!stored) log.logSafely("INSERT_RETRY category=kept") }
            }
        }

}

/**
 * Held for a whole delivery. A text can start the app: the start-up retry must
 * not insert the text that is being delivered at that moment.
 */
internal val providerInsertLock = Any()

/** True when the text has a row in Android's store, also when that row reads back differently. */
internal fun ProviderInsert.isInAndroidStore(): Boolean = when (this) {
    is ProviderInsert.Inserted, ProviderInsert.Duplicate -> true
    is ProviderInsert.Failed -> reason == org.evensteven.phone.sms.UNVERIFIED_INBOX_ROW
}

/** Reason: EvenSteven itself could not save the text, so no copy exists. */
internal const val STORE_SAVE_FAILED = "store_save_failed"

internal class DurableSmsDelivery(
    private val store: SmsStore,
    private val journal: SqliteDeliveryJournal,
    private val gateway: SmsProviderGateway,
    private val role: SmsRoleGate,
    private val log: (String) -> Unit = {},
    // alertMode precedes postSavedAlert so trailing-lambda call sites keep
    // binding the lambda to postSavedAlert.
    private val alertMode: InboundAlertMode = InboundAlertMode.ALL,
    // Alerts the user when a received text could not be stored (AUDIT Q9).
    private val postStorageFailureAlert: (String) -> AlertOutcome = { AlertOutcome.Suppressed("not_configured") },
    private val postSavedAlert: (String) -> AlertOutcome,
) {
    fun deliver(complete: IntakeOutcome.Complete): DurableDeliveryResult =
        synchronized(providerInsertLock) { deliverLocked(complete) }

    private fun deliverLocked(complete: IntakeOutcome.Complete): DurableDeliveryResult {
        val entryGate = role.checkHeldWithError("delivery", log)
        if (entryGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(entryGate, SmsRxCode.EXIT_ROLE_LOST, "delivery", log = log)
            return roleLost(null)
        }
        // The network repeats a text whose acknowledgment it missed. The user
        // already discarded this one, so it is not noted, stored or shown again.
        // The same words sent anew have another wire identity. If the decision
        // cannot be read the text is stored: better twice than lost. Asked first:
        // the refusals below also hold the text, under this same key.
        if (runCatching { journal.isDiscarded(HeldTextQueue.keyOf(complete)) }.getOrDefault(false)) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_JOURNAL_DUPLICATE, f = mapOf("reason" to "discarded"))
            return DurableDeliveryResult(DeliveryStatus.DUPLICATE)
        }
        // Fail-closed validation of a Complete handed directly (spec B.5): an unusable
        // subscription or wire identity refuses before any store/provider write.
        val subscriptionId = complete.message.key.subscriptionId
        if (subscriptionId < 0 || subscriptionId == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID) {
            log.logSafely("DELIVERY_REFUSED category=invalid_subscription")
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_BAD_SUBSCRIPTION,
                f = mapOf(
                    "subscription_id" to subscriptionId,
                    "reason" to "invalid_subscription",
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ),
            )
            // No copy exists anywhere yet: the notice must carry the text itself.
            alertStorageFailure(STORE_SAVE_FAILED)
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
        val identity = complete.wireIdentity.takeIf { !it.isNullOrEmpty() } ?: run {
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_HELD_UNCERTAIN,
                f = mapOf(
                    "reason" to "no_wire_identity",
                    "provider_id" to null,
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ),
            )
            // No copy exists anywhere yet: the notice must carry the text itself.
            alertStorageFailure(STORE_SAVE_FAILED)
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
        val assembled = complete.message
        val receipt = try {
            journal.reserve(identity, assembled.completedAt.coerceAtLeast(1))
        } catch (e: Throwable) {
            // Fail-closed seam guard (spec B.5 row 298): a throwing journal must never escape
            // deliver() without a terminal; no store has happened yet, so refuse uncertain.
            deliveryFailed("journal.reserve", e)
            // #1513 item 2: a failing private database must never gate Android's store.
            // Try the provider write anyway, best effort; only when it also fails does the
            // text survive solely in a notice.
            val degraded = degradedProviderWrite(
                identity,
                StoredMessage(
                    assembled.key.subscriptionId, assembled.key.sender, assembled.key.reference,
                    assembled.body, assembled.completedAt.coerceAtLeast(1), assembled.firstPartAt,
                ),
            )
            // No copy exists anywhere yet: the notice must carry the text itself.
            if (degraded) alertDegraded(complete, identity) else alertStorageFailure(STORE_SAVE_FAILED, identity)
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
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
        // #1513: noted before anything else can fail. A failure, a lost role or a
        // process kill from here on leaves the note, and retryProviderInserts
        // finishes the job later.
        noteForRetry(identity, message)
        val saveResult = try {
            store.saveAssembled(
                message, CompletedMarker(message.subscriptionId, message.sender, message.reference,
                    message.generation, receipt.receivedAt)
            )
        } catch (e: Throwable) {
            // Fail-closed seam guard (spec B.5 row 298): a throwing store must never escape
            // deliver() without a terminal; refuse uncertain.
            deliveryFailed("store.saveAssembled", e)
            // #1513 item 2: a failing private store must never gate Android's store. Try the
            // provider write anyway. The storage-failure notice stays only on the double
            // failure (our own copy and Android's store both failed); a successful provider
            // fallback supersedes it (independent review).
            val degraded = degradedProviderWrite(identity, message)
            if (degraded) alertDegraded(complete, identity) else alertStorageFailure(STORE_SAVE_FAILED, identity)
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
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

        var providerRowExists = false
        var insertFailureReason: String? = null
        val verifiedId = try {
            val preFindGate = roleGateNow()
            if (preFindGate.check != GateCheck.HELD) {
                FlightSmsRxRecorder.emitRoleGateExit(preFindGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                return roleLost(identity)
            }
            val existing = try {
                gateway.findProviderId(message)
            } catch (e: Throwable) {
                if (e is SecurityException || e is ProviderIdentityException) throw e // outer catch keeps attribution
                // Fail-closed seam guard (spec B.5 row 298): a throwing gateway must never
                // escape deliver() without a terminal.
                deliveryFailed("gateway.findProviderId", e)
                // The app's own store already has the text (saved above), so the
                // provider-failure notice ("has kept it") is true here.
                alertStorageFailure("find_provider_failed", identity)
                return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
            }
            when {
                // A claimed attempt may have committed before its acknowledgment.
                receipt.attempted -> existing
                // On the initial attempt, an existing row is not ours to adopt.
                existing != null -> {
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_ROW_EXISTS, f = mapOf("provider_row_id" to existing))
                    providerRowExists = true
                    null
                }
                else -> {
                    val preBeginGate = roleGateNow()
                    if (preBeginGate.check != GateCheck.HELD) {
                        FlightSmsRxRecorder.emitRoleGateExit(preBeginGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                        return roleLost(identity)
                    }
                    val began = try {
                        journal.beginAttempt(identity)
                    } catch (e: Throwable) {
                        // Fail-closed seam guard (spec B.5 row 298): a throwing journal must
                        // never escape deliver() without a terminal.
                        deliveryFailed("journal.beginAttempt", e)
                        // #1513 item 2: the provider write is tried even when the private
                        // database fails.
                        val degraded = degradedProviderWrite(identity, message)
                        if (degraded) alertDegraded(complete, identity) else alertStorageFailure("begin_attempt_failed", identity)
                        return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
                    }
                    if (!began) {
                        FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ATTEMPT_REFUSED, f = mapOf("wire_identity" to identity))
                        null
                    } else {
                        val postBeginGate = roleGateNow()
                        if (postBeginGate.check != GateCheck.HELD) {
                            FlightSmsRxRecorder.emitRoleGateExit(postBeginGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
                            return roleLost(identity)
                        }
                        val inserted = try {
                            insertNoted(identity, message)
                        } catch (e: Throwable) {
                            // Fail-closed seam guard (spec B.5 row 298): a throwing gateway must
                            // never escape deliver() without a terminal; the attempt was begun, so
                            // refuse uncertain instead of a silent provider write.
                            deliveryFailed("gateway.insert", e)
                            alertStorageFailure("provider_insert_exception", identity)
                            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
                        }
                        when (inserted) {
                            is ProviderInsert.Inserted -> inserted.providerId
                            is ProviderInsert.Duplicate -> {
                                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_ROW_EXISTS, f = mapOf("reason" to "duplicate"))
                                providerRowExists = true
                                null
                            }
                            is ProviderInsert.Failed -> {
                                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PROVIDER_INSERT_FAILED, f = mapOf("reason" to inserted.reason))
                                insertFailureReason = inserted.reason.takeIf { it.isNotBlank() }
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
        if (providerRowExists || (verifiedId != null && verifiedId > 0)) forgetRetry(identity)
        val afterInsertGate = roleGateNow()
        if (afterInsertGate.check != GateCheck.HELD) {
            FlightSmsRxRecorder.emitRoleGateExit(afterInsertGate, SmsRxCode.EXIT_ROLE_LOST_MIDWAY, "delivery", mapOf("wire_identity" to identity), log)
            return roleLost(identity)
        }
        if (verifiedId == null || verifiedId <= 0) {
            // Every early return gets its own terminal code (spec B.5). Paths that
            // already emitted a terminal get none extra: emit() suppresses a second
            // terminal on this delivery.
            val reason = insertFailureReason ?: when {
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
            // A text that cannot be stored must alert the user, not only log
            // (AUDIT Q9 / DurableSmsDelivery). The message is in the app's own
            // store; this tells the user the system inbox did not take it.
            // A provider row that already exists (duplicate) is the exception:
            // the text is already in the shared list, so it stays quiet, like
            // main's refused-text policy for duplicates (#1141). Quiet on
            // redelivery only when the journal proves a notice was posted
            // (receipt.alertDecided) — never merely because an attempt began:
            // a process killed before posting must tell the user on redelivery.
            if (!providerRowExists && !receipt.alertDecided) alertStorageFailure(reason, identity)
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
        FlightSmsRxRecorder.emit(
            SmsRxCode.PROVIDER_INSERTED,
            f = mapOf("provider_row_id" to verifiedId),
        )
        val acknowledgment = try {
            journal.acknowledge(identity, verifiedId)
        } catch (e: Throwable) {
            // Fail-closed seam guard: a throwing acknowledge after a successful provider insert
            // must never escape deliver() without its step terminal - the ack is uncertain, so
            // EXIT_HELD_UNCERTAIN (spec B.5 acknowledge row) closes the delivery, never STORED.
            logDeliveryFailure("journal.acknowledge", e)
            FlightSmsRxRecorder.emit(
                SmsRxCode.EXIT_HELD_UNCERTAIN,
                f = mapOf(
                    "reason" to "ack_failed",
                    "provider_id" to verifiedId,
                    "wire_identity" to identity,
                    "total_ms_since_deliver_intent" to FlightSmsRxRecorder.totalMsSinceDeliver(),
                ).plus(FlightSmsRxRecorder.exceptionFields(e)),
            )
            return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        }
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
                } catch (e: Throwable) {
                    // The message is stored, but the user-facing alert failed:
                    // record the category so the silent alert loss is diagnosable.
                    log.logSafely("ALERT_FAILED category=delivery error=${e.javaClass.simpleName}")
                    // The single ALERT_SUPPRESSED below carries the reason; this catch keeps a
                    // record-producing call so a silent hole cannot hide in it (spec B.5). A
                    // non-terminal code keeps the one-terminal rule intact for STORED.
                    // Throwable (Error included) so a throwing alert lambda can never escape
                    // deliver() without its terminal; RuntimeException paths unchanged.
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

    /**
     * One storage-failure notice attempt (AUDIT Q9): the user is told, and a
     * failing notice itself never escapes or changes the delivery outcome —
     * the [reason] decides the wording at the Android glue: [STORE_SAVE_FAILED]
     * (no copy anywhere, notice carries the text) vs any other reason (the
     * app's own store already saved the text above, so "has kept it" is true).
     * Callers must only pass a non-[STORE_SAVE_FAILED] reason after
     * `store.saveAssembled` succeeded.
     */
    private fun alertStorageFailure(reason: String, wireIdentity: String? = null) {
        // Always logged (category only, no payload): the reason must survive
        // even with flight recording off, so a beta tester can report it.
        log.logSafely("STORAGE_FAILURE category=${reason.substringBefore(':').substringBefore(' ') }")
        val outcome = runCatching { postStorageFailureAlert(reason) }
            .getOrElse { AlertOutcome.Suppressed("alert_post_failed") }
        when (outcome) {
            AlertOutcome.Posted -> {
                // Prove the user was told, so a redelivery stays quiet only
                // when a notice actually posted — never on assumption.
                if (wireIdentity != null) {
                    runCatching { journal.markAlertAnnounced(wireIdentity) }
                        .onFailure { logDeliveryFailure("journal.markAlertAnnounced", it) }
                }
                FlightSmsRxRecorder.emit(
                    SmsRxCode.ALERT_POSTED,
                    f = mapOf("storage_alert" to true, "reason" to reason),
                )
            }
            is AlertOutcome.Suppressed -> FlightSmsRxRecorder.emit(
                SmsRxCode.ALERT_SUPPRESSED,
                f = mapOf("storage_alert" to true, "reason" to reason),
            )
        }
    }

    /** A text that could not be stored is never silent: category and error class, no payload. */
    private fun logDeliveryFailure(seam: String, e: Throwable) =
        log.logSafely("DELIVERY_EXCEPTION category=$seam error=${e.javaClass.simpleName}")

    private fun noteForRetry(identity: String, message: StoredMessage) {
        runCatching { journal.recordRetry(identity, message) }
            .onFailure { logDeliveryFailure("journal.recordRetry", it) }
    }

    private fun forgetRetry(identity: String) {
        runCatching { journal.clearRetry(identity) }
            .onFailure { logDeliveryFailure("journal.clearRetry", it) }
    }

    /** The insert into Android's store; the retry note goes only when the text is there. */
    private fun insertNoted(identity: String, message: StoredMessage): ProviderInsert {
        noteForRetry(identity, message)
        return gateway.insert(message).also { if (it.isInAndroidStore()) forgetRetry(identity) }
    }

    /**
     * Our own bookkeeping failed (journal or private copy): Android's store is
     * tried all the same. True when the text is there afterwards. Never throws.
     */
    private fun degradedProviderWrite(identity: String, message: StoredMessage): Boolean =
        try {
            if (roleGateNow().check != GateCheck.HELD) false
            else {
                if (gateway.findProviderId(message) != null) { forgetRetry(identity); true }
                else insertNoted(identity, message).isInAndroidStore()
            }
        } catch (e: Throwable) {
            logDeliveryFailure("degradedProviderWrite", e)
            FlightSmsRxRecorder.emit(
                SmsRxCode.DECODED,
                f = mapOf("degraded_write_failed" to true, "exception" to e.javaClass.name),
            )
            false
        }

    /** The ordinary new-text notice for a text that reached Android's store without our bookkeeping. */
    private fun alertDegraded(complete: IntakeOutcome.Complete, identity: String) {
        val contact = complete.contact.toSenderContactOutcome()
        val outcome = if (!complete.alertAllowed || !decideInboundAlert(alertMode, contact)) {
            AlertOutcome.Suppressed(policySuppressReason(alertMode, contact))
        } else {
            runCatching { postSavedAlert(identity) }.getOrElse { AlertOutcome.Suppressed("alert_post_failed") }
        }
        when (outcome) {
            AlertOutcome.Posted -> FlightSmsRxRecorder.emit(SmsRxCode.ALERT_POSTED, f = mapOf("degraded" to true))
            is AlertOutcome.Suppressed -> FlightSmsRxRecorder.emit(
                SmsRxCode.ALERT_SUPPRESSED, f = mapOf("degraded" to true, "reason" to outcome.reason),
            )
        }
    }

    private fun deliveryFailed(seam: String, e: Throwable) {
        logDeliveryFailure(seam, e)
        FlightSmsRxRecorder.emit(
            SmsRxCode.EXIT_EXCEPTION,
            f = FlightSmsRxRecorder.exceptionFields(e).plus("seam" to seam),
        )
    }

    private fun policySuppressReason(alertMode: InboundAlertMode, contactOutcome: SenderContactOutcome): String =
        when {
            alertMode == InboundAlertMode.SAVED_SENDERS_ONLY &&
                contactOutcome != SenderContactOutcome.SAVED &&
                contactOutcome != SenderContactOutcome.CONSENT_GATED ->
                "saved_senders_only"
            else -> "policy"
        }

    /** One role check with its error, for the gate-exit records (spec B.5). */
    private fun roleGateNow(): GateCheckResult = role.checkHeldWithError("delivery", log)

    private fun roleLost(identity: String?, logRoleLost: Boolean = false): DurableDeliveryResult {
        if (identity != null) {
            runCatching { journal.suppressAlert(identity) }
                .onFailure { logDeliveryFailure("journal.suppressAlert", it) }
        }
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
} catch (e: Throwable) {
    log.logSafely("GATE_EXCEPTION category=$category gate=${e.javaClass.simpleName}")
    // The caller emits EXIT_GATE_EXCEPTION with its fields; this catch keeps a
    // record-producing call so a silent hole cannot hide in it (spec B.5). A
    // non-terminal code leaves the caller's terminal and its fields intact.
    // Throwable (Error included) so a failing gate can never crash onReceive or skip
    // the caller's terminal/FINISHED (spec B.5 fail-closed); RuntimeException paths unchanged.
    FlightSmsRxRecorder.emit(
        SmsRxCode.DECODED,
        f = mapOf("gate_check_failed" to true, "category" to category, "exception" to e.javaClass.name),
    )
    GateCheckResult(GateCheck.EXCEPTION, e)
}
