package org.evensteven.phone.sms.eligibility

import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsprovider.ProviderIdentityException
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.SenderContactOutcome
import org.evensteven.smsinbound.decideInboundAlert

internal enum class DeliveryStatus { STORED, DUPLICATE, HELD_UNCERTAIN, ROLE_LOST }
internal data class DurableDeliveryResult(val status: DeliveryStatus, val alerted: Boolean = false)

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
        Receipt(
            (row.getValue("generation") as Number).toLong(),
            (row.getValue("received_at") as Number).toLong(),
            (row.getValue("attempted") as Number).toInt() == 1,
            (row["provider_id"] as? Number)?.toLong(),
        )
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
    private val postSavedAlert: (String) -> Boolean,
) {
    fun deliver(complete: IntakeOutcome.Complete): DurableDeliveryResult {
        if (!roleHeld("delivery")) return roleLost(null)
        val identity = complete.wireIdentity ?: return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        val assembled = complete.message
        val receipt = journal.reserve(identity, assembled.completedAt.coerceAtLeast(1))
        if (receipt.providerId != null) return DurableDeliveryResult(DeliveryStatus.DUPLICATE)
        val message = StoredMessage(
            assembled.key.subscriptionId, assembled.key.sender, assembled.key.reference,
            assembled.body, receipt.receivedAt, receipt.generation,
        )
        store.saveAssembled(
            message, CompletedMarker(message.subscriptionId, message.sender, message.reference,
                message.generation, receipt.receivedAt)
        )

        val verifiedId = try {
            if (!roleHeld("delivery")) return roleLost(identity)
            val existing = gateway.findProviderId(message)
            when {
                // A claimed attempt may have committed before its acknowledgment.
                receipt.attempted -> existing
                // On the initial attempt, an existing row is not ours to adopt.
                existing != null -> null
                !roleHeld("delivery") -> return roleLost(identity)
                !journal.beginAttempt(identity) -> null
                !roleHeld("delivery") -> return roleLost(identity)
                else -> (gateway.insert(message) as? ProviderInsert.Inserted)?.providerId
            }
        } catch (e: SecurityException) {
            log.logSafely("GATE_EXCEPTION category=delivery gate=${e.javaClass.simpleName}")
            return roleLost(identity, logRoleLost = false)
        } catch (e: ProviderIdentityException) {
            log.logSafely("GATE_EXCEPTION category=delivery gate=${e.javaClass.simpleName}")
            null
        }
        if (!roleHeld("delivery")) return roleLost(identity)
        if (verifiedId == null || verifiedId <= 0) return DurableDeliveryResult(DeliveryStatus.HELD_UNCERTAIN)
        val acknowledgment = journal.acknowledge(identity, verifiedId)
        if (acknowledgment == SqliteDeliveryJournal.Acknowledgment.DUPLICATE)
            return DurableDeliveryResult(DeliveryStatus.DUPLICATE)

        val contactOutcome = when (complete.contact) {
            is ContactResult.Found -> SenderContactOutcome.SAVED
            is ContactResult.Missing -> SenderContactOutcome.UNSAVED
            is ContactResult.TimedOut, is ContactResult.AccessRevoked -> SenderContactOutcome.LOOKUP_FAILED
        }
        val allowedByPolicy = complete.alertAllowed && decideInboundAlert(alertMode, contactOutcome)
        if (acknowledgment == SqliteDeliveryJournal.Acknowledgment.EVALUATE_ALERT && !allowedByPolicy) {
            log.logSafely("inbound_alert_suppressed mode=$alertMode outcome=$contactOutcome")
        }
        val alerted = acknowledgment == SqliteDeliveryJournal.Acknowledgment.EVALUATE_ALERT &&
            allowedByPolicy && roleHeld("delivery") && try {
            postSavedAlert(identity)
        } catch (_: RuntimeException) {
            false
        }
        return DurableDeliveryResult(DeliveryStatus.STORED, alerted)
    }

    private fun roleHeld(category: String): Boolean = when (role.checkHeld(category, log)) {
        GateCheck.HELD -> true
        GateCheck.ROLE_LOST -> {
            log.logSafely("ROLE_LOST category=$category")
            false
        }
        GateCheck.EXCEPTION -> false // gate_exception already logged by checkHeld
    }

    private fun roleLost(identity: String?, logRoleLost: Boolean = false): DurableDeliveryResult {
        if (identity != null) journal.suppressAlert(identity)
        if (logRoleLost) log.logSafely("ROLE_LOST category=delivery")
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

internal fun SmsRoleGate.checkHeld(category: String, log: (String) -> Unit): GateCheck = try {
    if (isSmsRoleHeld()) GateCheck.HELD else GateCheck.ROLE_LOST
} catch (e: RuntimeException) {
    log.logSafely("GATE_EXCEPTION category=$category gate=${e.javaClass.simpleName}")
    GateCheck.EXCEPTION
}

internal fun SmsRoleGate.isHeld(): Boolean = try {
    isSmsRoleHeld()
} catch (_: RuntimeException) {
    false
}
