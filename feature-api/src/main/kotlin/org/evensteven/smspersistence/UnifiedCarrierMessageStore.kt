package org.evensteven.smspersistence

import org.evensteven.smsprovider.InboundMmsTransferState
import org.evensteven.smsprovider.MmsPartType
import org.evensteven.smsprovider.MmsThreadKey
import org.evensteven.smsprovider.MmsTransferFailure
import org.evensteven.smsprovider.SequencedMmsPart

/**
 * Unified SMS+MMS thread store contract (issue #42 / #448, P1-C v1.2.0).
 *
 * One chronological thread store holds both SMS and MMS entries so the
 * EvenSteven Messages UI can render a single thread list backed by
 * `cellular`, with SMS and MMS coexisting and existing history intact.
 *
 * Pure Kotlin/JVM: no Android imports and no Android types. Rows are
 * supplied by an adapter that reads the Android Telephony provider; this
 * core only owns the model, the idempotent import key and the folder
 * queries.
 *
 * Import identity
 * ---------------
 * Every entry is keyed by `(subscriptionId, kind, providerRowId | transactionId)`:
 *   - SMS: [providerRowId] is the Telephony SMS `_id`; [transactionId] is null.
 *   - MMS: [transactionId] is the MMS transaction-id; [providerRowId] is null.
 * Re-importing the same key (upgrade, reinstall, repeated sync) updates the
 * existing entry in place and never creates a second row, so historical
 * messages survive re-sync.
 *
 * Folders
 * -------
 * Each entry lives in exactly one folder: [CarrierFolder.INBOX] or
 * [CarrierFolder.BLOCKED]. The inbox query ([inbox]) returns only INBOX
 * entries so blocked senders stay hidden from the primary view, while the
 * blocked query ([blocked]) returns only BLOCKED entries so they remain
 * inspectable and restorable without data loss. [block] and [unblock] move
 * an entry between folders; neither deletes nor duplicates it.
 *
 * Multi-SIM
 * ---------
 * Every query can be scoped to one [subscriptionId]; subscriptions are
 * isolated and never leak into each other's results.
 *
 * No-leak convention
 * ------------------
 * [toString] overrides print only summary fields: ids, folder, kind,
 * receivedAt, attachment counts and the MMS thread key (a participant hash,
 * never a participant id). Bodies, addresses, part names, locators and part
 * text are never printed.
 */

/** One side of a carrier conversation: SMS or MMS. */
enum class CarrierMessageKind {
    SMS,
    MMS,
}

/** One folder a carrier message can live in. */
enum class CarrierFolder {
    INBOX,
    BLOCKED,
}

/** Import outcome of [UnifiedCarrierMessageStore.importMessage]. */
enum class ImportResult {
    /** No entry with this key existed; a row was created. */
    INSERTED,
    /** An entry with this key already existed; it was updated in place, no new row. */
    REIMPORTED,
}

/**
 * Immutable reference to one stored entry: its import identity.
 *
 * Keyed by `(subscriptionId, kind, providerRowId | transactionId)` so the
 * same provider row (re-)imported after upgrade or reinstall resolves to the
 * same entry and is never duplicated.
 */
data class CarrierMessageRef(
    val subscriptionId: Int,
    val kind: CarrierMessageKind,
    /** Telephony SMS `_id` for SMS; null for MMS. */
    val providerRowId: Long?,
    /** MMS transaction-id for MMS; null for SMS. */
    val transactionId: String?,
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
        val hasRow = providerRowId != null
        val hasTx = transactionId?.isNotBlank() == true
        require(
            when (kind) {
                CarrierMessageKind.SMS -> hasRow && !hasTx
                CarrierMessageKind.MMS -> hasTx && !hasRow
            },
            {
                "SMS requires providerRowId and no transactionId; " +
                    "MMS requires transactionId and no providerRowId"
            },
        )
    }

    /** Canonical import key: `(subscriptionId, kind, providerRowId | transactionId)`. */
    val key: String = buildString {
        append("carrier:${subscriptionId}:${kind.name}")
        providerRowId?.let { append(":row=$it") }
        transactionId?.let { append(":tx=$it") }
    }
}

/** One attachment descriptor on an MMS thread entry. No payload bytes. */
data class MmsAttachment(
    val sequence: Int,
    val type: MmsPartType,
    val contentType: String,
    val sizeBytes: Long,
    val name: String?,
    val location: String?,
    /** Download state of this part's transfer. */
    val downloadState: InboundMmsTransferState,
    /** Category-only transfer failure, if any. */
    val failure: MmsTransferFailure?,
) {
    init {
        require(sequence >= 0) { "attachment sequence must not be negative" }
        require(contentType.isNotBlank()) { "content type must not be blank" }
        require(sizeBytes >= 0) { "attachment size must not be negative" }
    }

    override fun toString(): String =
        "MmsAttachment(sequence=$sequence, type=$type, contentType=$contentType, " +
            "sizeBytes=$sizeBytes, namePresent=${name != null}, locationPresent=${location != null}, " +
            "state=$downloadState, failure=$failure)"
}

/**
 * One unified thread entry: an SMS or an MMS message in chronological order.
 *
 * [attachments] is empty for SMS. [threadKey] is set for MMS only and names
 * the thread (`mms:<subscriptionId>:<hash>`) so group MMS (3+ participants)
 * and direct threads (2 participants sharing one participant) are distinct.
 */
data class UnifiedThreadEntry(
    val subscriptionId: Int,
    val kind: CarrierMessageKind,
    val providerRowId: Long?,
    val transactionId: String?,
    val folder: CarrierFolder,
    val address: String?,
    val body: String?,
    val receivedAt: Long,
    val read: Boolean,
    val attachments: List<MmsAttachment>,
    val threadKey: MmsThreadKey?,
) {
    init {
        require(subscriptionId >= 0) { "subscription id must not be negative" }
        require(receivedAt >= 0) { "receivedAt must not be negative" }
        CarrierMessageRef(subscriptionId, kind, providerRowId, transactionId)
    }

    /** This entry's import identity. */
    val ref: CarrierMessageRef
        get() = CarrierMessageRef(subscriptionId, kind, providerRowId, transactionId)

    /** Whether this is a group MMS thread (more than two participants). */
    val isGroupMms: Boolean
        get() = kind == CarrierMessageKind.MMS && threadKey?.isGroup == true

    override fun toString(): String =
        "UnifiedThreadEntry(subscriptionId=$subscriptionId, kind=$kind, " +
            "folder=$folder, receivedAt=$receivedAt, read=$read, " +
            "attachmentCount=${attachments.size}, threadKey=$threadKey)"
}

/** One MMS thread: all MMS entries sharing one [MmsThreadKey]. */
data class MmsThread(
    val key: MmsThreadKey,
    val entries: List<UnifiedThreadEntry>,
)

/**
 * Persistence contract for the unified SMS+MMS thread store, separate from
 * any storage detail. An in-memory reference implementation is provided by
 * [InMemoryUnifiedCarrierMessageStore]; a production implementation backs
 * this over SQLite or DataStore.
 *
 * Ordering (#609): every entry list is oldest first in arrival order — the
 * store's monotonic insertion counter primary, wall [receivedAt] demoted to a
 * display-only secondary tie-break, so a device clock jump never reorders
 * history. Re-import updates an existing entry in place and preserves its
 * insertion position. The thread list of [mmsThreads] itself stays
 * participant-hash ordered (deterministic, clock-immune).
 */
interface UnifiedCarrierMessageStore {
    /**
     * Idempotent import of one entry.
     *
     * Keyed by [entry.ref]. When no entry with this key exists it is created
     * and [ImportResult.INSERTED] is returned. When an entry with this key
     * already exists its mutable fields (address, body, read, receivedAt,
     * attachments, threadKey) are updated in place and
     * [ImportResult.REIMPORTED] is returned; no second row is ever created,
     * so re-syncing after upgrade or reinstall never duplicates history.
     *
     * The entry's [folder] is owned by [block]/[unblock] and is preserved on
     * re-import: a blocked message stays blocked across re-sync.
     */
    fun importMessage(entry: UnifiedThreadEntry): ImportResult

    /** The entry with this import identity, or null when none exists. */
    fun entry(ref: CarrierMessageRef): UnifiedThreadEntry?

    /** Every entry for [subscriptionId] (all folders), oldest first. */
    fun all(subscriptionId: Int? = null): List<UnifiedThreadEntry>

    /** Primary inbox entries only ([CarrierFolder.INBOX]), oldest first. */
    fun inbox(subscriptionId: Int? = null): List<UnifiedThreadEntry>

    /** Blocked-folder entries only ([CarrierFolder.BLOCKED]), oldest first. */
    fun blocked(subscriptionId: Int? = null): List<UnifiedThreadEntry>

    /** MMS entries grouped by thread key; SMS entries are excluded. */
    fun mmsThreads(subscriptionId: Int? = null): List<MmsThread>

    /** Mark the entry read/unread. Returns false when no such entry. */
    fun markRead(ref: CarrierMessageRef, read: Boolean = true): Boolean

    /**
     * Move an INBOX entry to the Blocked folder.
     * Returns true when the entry is in BLOCKED after the call, false when no such entry exists.
     */
    fun block(ref: CarrierMessageRef): Boolean

    /**
     * Move a BLOCKED entry back to the inbox.
     * Returns true when the entry is in INBOX after the call, false when no such entry exists.
     */
    fun unblock(ref: CarrierMessageRef): Boolean

    /** Remove the entry. Returns false when no such entry. */
    fun delete(ref: CarrierMessageRef): Boolean

    fun count(subscriptionId: Int? = null): Int
    fun count(folder: CarrierFolder, subscriptionId: Int? = null): Int

    fun close()
}

/**
 * Pure in-memory reference implementation of [UnifiedCarrierMessageStore].
 *
 * Suitable for unit tests and UI previews: no Android, no filesystem, no
 * concurrency guarantees beyond single-threaded use. Entries are stored in
 * a map keyed by [CarrierMessageRef.key], so import is idempotent and
 * re-import updates the existing entry in place.
 */
class InMemoryUnifiedCarrierMessageStore : UnifiedCarrierMessageStore {

    private val entries = mutableMapOf<String, UnifiedThreadEntry>()
    private val insertionOrder = mutableMapOf<String, Long>()
    private var nextInsertion = 0L

    override fun importMessage(entry: UnifiedThreadEntry): ImportResult {
        val key = entry.ref.key
        val existing = entries[key]
        if (existing == null) {
            insertionOrder[key] = nextInsertion
            nextInsertion++
            entries[key] = entry
            return ImportResult.INSERTED
        }
        // Re-import: refresh content in place, preserve folder and insertion order.
        entries[key] = existing.copy(
            address = entry.address,
            body = entry.body,
            read = entry.read,
            receivedAt = entry.receivedAt,
            attachments = entry.attachments,
            threadKey = entry.threadKey,
        )
        return ImportResult.REIMPORTED
    }

    override fun entry(ref: CarrierMessageRef): UnifiedThreadEntry? = entries[ref.key]

    override fun all(subscriptionId: Int?): List<UnifiedThreadEntry> =
        entries.values
            .filter { subscriptionId == null || it.subscriptionId == subscriptionId }
            // #609: arrival order primary (insertion counter), wall receivedAt
            // demoted to a display-only tie-break: a device clock jump must
            // never reorder history.
            .sortedWith(
                compareBy({ insertionOrder[it.ref.key] ?: 0L }, { it.receivedAt }),
            )

    override fun inbox(subscriptionId: Int?): List<UnifiedThreadEntry> =
        all(subscriptionId).filter { it.folder == CarrierFolder.INBOX }

    override fun blocked(subscriptionId: Int?): List<UnifiedThreadEntry> =
        all(subscriptionId).filter { it.folder == CarrierFolder.BLOCKED }

    override fun mmsThreads(subscriptionId: Int?): List<MmsThread> {
        val grouped = entries.values
            .filter {
                it.kind == CarrierMessageKind.MMS &&
                    (subscriptionId == null || it.subscriptionId == subscriptionId)
            }
            .groupBy { it.threadKey!! }
        // Thread list order stays the participant-hash sort: deterministic and
        // clock-immune (#609); wall never enters thread ordering.
        return grouped.entries.sortedBy { it.key.value }.map {
            MmsThread(
                key = it.key,
                // #609: arrival order primary (insertion counter), wall receivedAt
                // demoted to a display-only tie-break inside each thread.
                entries = it.value.sortedWith(
                    compareBy({ insertionOrder[it.ref.key] ?: 0L }, { it.receivedAt }),
                ),
            )
        }
    }

    override fun markRead(ref: CarrierMessageRef, read: Boolean): Boolean {
        val existing = entries[ref.key] ?: return false
        if (existing.read == read) return true
        entries[ref.key] = existing.copy(read = read)
        return true
    }

    override fun block(ref: CarrierMessageRef): Boolean {
        val existing = entries[ref.key] ?: return false
        if (existing.folder == CarrierFolder.BLOCKED) return true
        entries[ref.key] = existing.copy(folder = CarrierFolder.BLOCKED)
        return true
    }

    override fun unblock(ref: CarrierMessageRef): Boolean {
        val existing = entries[ref.key] ?: return false
        if (existing.folder == CarrierFolder.INBOX) return true
        entries[ref.key] = existing.copy(folder = CarrierFolder.INBOX)
        return true
    }

    override fun delete(ref: CarrierMessageRef): Boolean =
        entries.remove(ref.key) != null

    override fun count(subscriptionId: Int?): Int =
        entries.values.count { subscriptionId == null || it.subscriptionId == subscriptionId }

    override fun count(folder: CarrierFolder, subscriptionId: Int?): Int =
        entries.values.count {
            it.folder == folder && (subscriptionId == null || it.subscriptionId == subscriptionId)
        }

    override fun close() {
        // In-memory: nothing to release.
    }
}
