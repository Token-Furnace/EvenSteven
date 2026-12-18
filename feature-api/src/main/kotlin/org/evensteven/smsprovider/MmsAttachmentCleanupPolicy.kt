package org.evensteven.smsprovider

/**
 * Pure decision planner for MMS staged attachment/part temp files
 * (issue #42 residual slice).
 *
 * The platform adapter stages one temp file per outgoing/incoming part;
 * this core decides, with no disk access of its own, which staged files
 * to delete and which to keep. The plan is a pure function of the supplied
 * [StagedAttachment] records and [StagedTransferSnapshot] views, so the
 * adapter can apply it or hand it to its own retention path.
 *
 * Rules, in precedence order:
 *
 *  1. A staged file whose transfer is currently in flight
 *     ([StagedTransferState.QUEUED], [SENDING] or [DOWNLOADING]) is never
 *     deleted and is never evicted by the cache ceiling.
 *  2. Terminal transfers ([SENT_CLEANED], [FAILED_TERMINAL],
 *     [CANCELLED]) are deleted immediately, no matter how fresh they are.
 *  3. Orphaned staged files (no matching active transfer) older than
 *     [orphanTtlMs] are deleted; older means strictly past the TTL.
 *  4. Expired failed retries (a [FAILED_RETRY] snapshot whose failure is
 *     strictly older than [failedRetryTtlMs]) are deleted.
 *  5. Finally the kept set is evicted oldest-first — never the
 *     in-flight ones — until the kept byte total is at or under
 *     [maxCacheBytes].
 *
 * No log channel and no disk access: nothing here logs and no file is
 * opened, deleted or renamed. Zero PII in [toString]: attachment ids,
 * transfer ids, file names, URIs and addresses never appear.
 */

/** States of a transfer referencing a staged attachment/part. */
enum class StagedTransferState {
    /** Queued for dispatch; protected. */
    QUEUED,

    /** Send in flight; protected. */
    SENDING,

    /** Download in flight; protected. */
    DOWNLOADING,

    /** Sent; the staged temp file is terminal and is deleted. */
    SENT_CLEANED,

    /** Permanently failed; the staged temp file is terminal and is deleted. */
    FAILED_TERMINAL,

    /** Cancelled; the staged temp file is terminal and is deleted. */
    CANCELLED,

    /** Failed with a retry pending; kept until the retry is expired. */
    FAILED_RETRY;

    /** Whether the transfer is in flight; in-flight files are never deleted. */
    val inFlight: Boolean
        get() = this == QUEUED || this == SENDING || this == DOWNLOADING

    /** Whether the transfer is terminal; terminal files are deleted at once. */
    val terminal: Boolean
        get() = this == SENT_CLEANED || this == FAILED_TERMINAL || this == CANCELLED
}

/**
 * One staged attachment/part temp file record. Pure data with no disk
 * access.
 *
 * [id] and [transferId] are opaque and are deliberately absent from
 * [toString]: an id may encode a file name, URI or recipient address, so a
 * debug print must not reveal it.
 *
 * A null [transferId] means the staged file has no known transfer: it is
 * orphaned and is handled by the orphan rule, not by any transfer state.
 */
data class StagedAttachment(
    val id: String,
    val transferId: String?,
    val sizeBytes: Long,
    val stagedAtMillis: Long,
) {
    init {
        require(id.isNotBlank()) { "staged attachment id must not be blank" }
        require(transferId == null || transferId.isNotBlank()) {
            "transfer id must not be blank"
        }
        require(sizeBytes >= 0) { "staged size must not be negative" }
        require(stagedAtMillis >= 0) { "staged timestamp must not be negative" }
    }

    override fun toString(): String =
        "StagedAttachment(sizeBytes=$sizeBytes, stagedAtMillis=$stagedAtMillis, " +
            "transferIdPresent=${transferId != null})"
}

/**
 * Opaque view of one transfer's state — the caller's own registry,
 * snapshotted for this planner. Pure data; no disk access.
 *
 * [transferId] must be non-blank and unique within one [plan] call.
 * [failedAtMillis] is required for [StagedTransferState.FAILED_RETRY] and
 * ignored otherwise. It is absent from [toString].
 */
data class StagedTransferSnapshot(
    val transferId: String,
    val state: StagedTransferState,
    val failedAtMillis: Long? = null,
) {
    init {
        require(transferId.isNotBlank()) { "transfer id must not be blank" }
        require(failedAtMillis == null || failedAtMillis >= 0) {
            "failed timestamp must not be negative"
        }
        require(state != StagedTransferState.FAILED_RETRY || failedAtMillis != null) {
            "a failed retry requires a failed timestamp"
        }
    }

    override fun toString(): String =
        "StagedTransferSnapshot(state=$state, " +
            "failedAtMillisPresent=${failedAtMillis != null})"
}

/**
 * The exact decision [MmsAttachmentCleanupPolicy.plan] computes.
 *
 * [deleteIds] and [keepIds] are attachment ids in input order for the
 * initial classification, then in eviction order for any later cache-
 * ceiling evictions. [reclaimedBytes] is the byte sum over [deleteIds].
 * [toString] prints only counts and bytes, never ids or opaque values.
 */
data class CleanupPlan(
    val deleteIds: List<String>,
    val keepIds: List<String>,
    val reclaimedBytes: Long,
) {
    val deleteCount: Int
        get() = deleteIds.size

    val keepCount: Int
        get() = keepIds.size

    override fun toString(): String =
        "CleanupPlan(deleteCount=$deleteCount, keepCount=$keepCount, " +
            "reclaimedBytes=$reclaimedBytes)"
}

/**
 * Pure cleanup/retention planner. No Android, no JVM-IO on disk: the plan
 * is returned as data and the adapter applies it.
 *
 * [maxCacheBytes] is the ceiling on the kept bytes; in-flight staged files
 * are exempt and may exceed it (they are never evicted). [orphanTtlMs] is
 * the age at which an orphaned staged file is scheduled for deletion.
 * [failedRetryTtlMs] is the failure age at which a [FAILED_RETRY]
 * transfer is scheduled for deletion. [nowMillis] is the clock source,
 * injected so the plan is deterministic in tests.
 */
class MmsAttachmentCleanupPolicy(
    val maxCacheBytes: Long,
    val orphanTtlMs: Long,
    val failedRetryTtlMs: Long,
    val nowMillis: Long,
) {
    init {
        require(maxCacheBytes >= 0) { "max cache bytes must not be negative" }
        require(orphanTtlMs >= 0) { "orphan ttl must not be negative" }
        require(failedRetryTtlMs >= 0) { "failed retry ttl must not be negative" }
        require(nowMillis >= 0) { "now must not be negative" }
    }

    fun plan(
        staged: List<StagedAttachment>,
        transfers: List<StagedTransferSnapshot>,
    ): CleanupPlan {
        require(staged.distinctBy { it.id }.size == staged.size) {
            "staged attachment ids must be distinct"
        }
        require(transfers.distinctBy { it.transferId }.size == transfers.size) {
            "transfer ids must be distinct"
        }
        val byId = transfers.associateBy { it.transferId }

        val keeps = mutableListOf<StagedAttachment>()
        val deletes = mutableListOf<StagedAttachment>()
        for (entry in staged) {
            val snapshot = entry.transferId?.let { byId[it] }
            val delete = when {
                // Rule 1: a transfer currently in flight protects the file.
                snapshot != null && snapshot.state.inFlight -> false
                // Rule 2: terminal transfers are scheduled for deletion at once.
                snapshot != null && snapshot.state.terminal -> true
                // Rule 4: an expired failed retry is scheduled for deletion.
                snapshot != null && snapshot.state == StagedTransferState.FAILED_RETRY ->
                    nowMillis - snapshot.failedAtMillis!! > failedRetryTtlMs
                // Rule 3: orphans (no matching active transfer) older than the TTL.
                else -> nowMillis - entry.stagedAtMillis > orphanTtlMs
            }
            if (delete) deletes += entry else keeps += entry
        }

        // Rule 5: enforce the cache ceiling over the kept, non-in-flight set.
        var keptBytes = keeps.sumOf { it.sizeBytes }
        if (keptBytes > maxCacheBytes) {
            val evictable = keeps
                .filter { entry ->
                    val snapshot = entry.transferId?.let { byId[it] }
                    !(snapshot != null && snapshot.state.inFlight)
                }
                // Kotlin's sortedBy is stable: equal stagedAtMillis keeps input order.
                .sortedBy { it.stagedAtMillis }
            for (entry in evictable) {
                if (keptBytes <= maxCacheBytes) break
                keeps.remove(entry)
                deletes += entry
                keptBytes -= entry.sizeBytes
            }
        }

        return CleanupPlan(
            deleteIds = deletes.map { it.id },
            keepIds = keeps.map { it.id },
            reclaimedBytes = deletes.sumOf { it.sizeBytes },
        )
    }
}
