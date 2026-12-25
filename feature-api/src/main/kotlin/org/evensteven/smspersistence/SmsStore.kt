package org.evensteven.smspersistence

/**
 * Separate SMS persistence contract with an idempotent SQLite implementation
 * (issue #39).
 *
 * No Android imports and no SMS code: rows are supplied by an adapter. No
 * production activation.
 *
 * Invariants:
 * - an insert is idempotent: redelivery of the same
 *   (subscriptionId, sender, reference, generation) never creates a second
 *   row; `generation` is the message's first-part timestamp, so a reference
 *   legitimately reused later is stored as a new row instead of being lost;
 * - a transaction is atomic: a crash before commit leaves no row, a crash
 *   after commit leaves exactly one row and redelivery is a duplicate;
 * - inbound rows are retained unread regardless of alerts: showing an alert
 *   never marks a row read or deletes it. Nothing deletes inbound rows;
 * - completed markers are a bounded cache: they are pruned by age, and
 *   pruning them never touches inbound rows;
 * - storing an assembled message and its marker is one transaction, and an
 *   alert is decided once (the first decider, never replaced);
 * - SIM subscriptions are isolated: uniqueness includes the subscription and
 *   every query can be scoped to one.
 */

data class StoredMessage(
    val subscriptionId: Int,
    val sender: String,
    val reference: Int,
    val body: String,
    val receivedAt: Long,
    /** First-part timestamp; distinguishes a reused reference. */
    val generation: Long = 0,
    /** Provider row identity, set when the provider committed the message. */
    val providerId: Long? = null,
)

/** Durable marker so a restart does not assemble the same message twice. */
data class CompletedMarker(
    val subscriptionId: Int,
    val sender: String,
    val reference: Int,
    val generation: Long,
    val completedAt: Long,
)

/** Audit entry for SMS screening decisions. */
data class SmsAuditEntry(
    val id: Long? = null,
    val messageId: String,  // providerId from StoredMessage
    val sender: String,
    val decision: SmsDecision,
    val reason: String,
    val timestampMs: Long,
    /**
     * Line attribution: the subscription/account key of the entry's origin
     * line, as appropriate per entry origin (carrier SMS: the carrier
     * account id of its subscription; SIP texts: the account key). Null
     * only when the origin provides no line; a legacy row without the
     * column decodes unknown-line null and never guesses one.
     */
    val line: String? = null,
) {
    companion object {
        /**
         * Fail-closed decode of one stored audit row, legacy rows included.
         * An unknown decision name yields null (never guessed, never
         * defaulted to BLOCKED/ALLOWED); a legacy row whose line column is
         * absent, null or blank decodes line = null — the unknown line is
         * never guessed either.
         */
        fun fromStorage(row: Map<String, Any?>): SmsAuditEntry? {
            val decision = SmsDecision.fromStorage(row["decision"] as? String) ?: return null
            val messageId = row["message_id"] as? String ?: return null
            val sender = row["sender"] as? String ?: return null
            val timestampMs = (row["timestamp_ms"] as? Number)?.toLong() ?: return null
            val line = (row["line"] as? String)?.takeIf { it.isNotBlank() }
            return SmsAuditEntry(
                id = (row["id"] as? Number)?.toLong(),
                messageId = messageId,
                sender = sender,
                decision = decision,
                reason = row["reason"] as? String ?: "",
                timestampMs = timestampMs,
                line = line,
            )
        }
    }
}

/**
 * Screening decision as recorded in the audit trail. Distinct values are
 * distinct decisions: a folder reject ([ScreeningOutcome.Reject], keyword
 * `reject_to_folder`) records BLOCKED, a silent reject
 * ([ScreeningOutcome.SilentReject], keyword `silent_reject`) records
 * SILENT_REJECT, and an allowed decision records ALLOWED. Legacy stored
 * names BLOCKED/ALLOWED are unchanged; [fromStorage] never guesses an
 * unknown stored name.
 */
enum class SmsDecision { BLOCKED, SILENT_REJECT, ALLOWED; companion object {
    /** Fail-closed decode of one stored decision name; unknown -> null, never guessed. */
    fun fromStorage(name: String?): SmsDecision? =
        if (name == null) null else SmsDecision.entries.firstOrNull { it.name == name }
} }

/** Keyword rule entry (stored as "pattern|action" string in config). */
data class SmsKeywordRule(
    val pattern: String,
    val action: String  // "silent_reject" or "reject_to_folder"
)

data class StoredRow(
    val id: Long,
    val message: StoredMessage,
    val unread: Boolean,
)

enum class InsertResult { INSERTED, DUPLICATE }

/** Minimal SQL surface; a real SQLite connection is supplied by the adapter. */
interface SqlDatabase {
    fun execute(sql: String, args: List<Any?> = emptyList()): Int
    fun query(sql: String, args: List<Any?> = emptyList()): List<Map<String, Any?>>
    fun <T> transaction(block: () -> T): T
    fun <T> schemaTransaction(block: () -> T): T = transaction(block)
}

/** Persistence contract, separate from any SQLite detail. */
interface SmsStore {
    fun insert(message: StoredMessage): InsertResult
    fun markRead(id: Long): Boolean
    fun onAlert(id: Long, shownAt: Long)
    fun unread(subscriptionId: Int? = null): List<StoredRow>
    fun count(): Int

    /** Record or refresh the completed marker for one message key. */
    fun recordCompleted(marker: CompletedMarker)

    /** Markers completed at or after [since], for restart recovery. */
    fun completedMarkers(since: Long): List<CompletedMarker>

    /** The inbox row with this provider identity, for ambiguous success. */
    fun findByProviderId(providerId: Long): StoredRow?

    /** Drop completed markers older than [before]; inbound rows are kept. */
    fun pruneCompleted(before: Long): Int

    /**
     * Atomically store an assembled message and its completed marker.
     * A crash before COMMIT leaves neither; after COMMIT both are durable.
     */
    fun saveAssembled(message: StoredMessage, marker: CompletedMarker): InsertResult

    /**
     * Single alert decision: record the alert once and return true only to
     * the first decider. Concurrent deciders for the same message cannot
     * double-alert, and the inbound row is never touched. A decision for a
     * message that is missing or already read is stale and canceled (false).
     */
    fun decideAlert(message: StoredMessage, shownAt: Long): Boolean

    /**
     * Withdraw the alert for a message (for example after it was read).
     * Returns true when an alert row was removed. The inbox row is kept.
     */
    fun cancelAlert(message: StoredMessage): Boolean

    /**
     * Save a blocked SMS to the blocked folder.
     * The blocked message is kept visible in a blocked folder (not silently dropped/lost).
     * Returns INSERTED if the message was stored, DUPLICATE if already present.
     */
    fun saveBlockedSms(message: StoredMessage): InsertResult

    /**
     * Query blocked messages for a given subscription.
     */
    fun blockedMessages(subscriptionId: Int): List<StoredRow>

    /**
     * Query keyword rules from persistent storage.
     */
    fun keywordRules(): List<SmsKeywordRule>

    /**
     * Record an SMS screening decision for audit purposes.
     * Every blocked SMS writes a row so nothing is silently lost.
     */
    fun auditSmsDecision(entry: SmsAuditEntry)

    fun close()
}
