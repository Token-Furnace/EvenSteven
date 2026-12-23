package org.evensteven.smsprovider

/**
 * Pure MMS content-transfer controller (issue #42 residual slice).
 *
 * The controller owns fetched bytes and transfer-state transitions; the
 * platform fetch itself is the injected [MmsContentFetcher], faked in JVM
 * tests. No Android types, no receiver, no persistence and no wiring into
 * the SIP `VoipMessageRepository` in this slice.
 *
 * Delivery de-duplication is keyed by `(subscriptionId, transactionId)`:
 * a second identical delivery returns the existing record untouched and
 * never re-invokes the fetcher, while a distinct transaction id -- even
 * for the same participants -- is a separate record.
 *
 * Transitions: `PENDING_DOWNLOAD -> DOWNLOADING -> READY | FAILED`, or
 * `-> UNAVAILABLE` when access is revoked. Interrupted/cancelled attempts
 * end FAILED and invoke [releaseTemp] exactly once per record; every other
 * terminal path discards partial bytes without retaining them. Fetched
 * bytes are retained only on READY, bounded by [maxPartBytes] per part and
 * [maxMessageBytes] per message; an oversize fetch fails the message and
 * retains nothing.
 *
 * Category-only cleanup failures go to the injected [MmsTransferController]
 * log channel (default no-op): a failing temp release is recorded by
 * exception category, never by exception text, and a throwing logger can
 * never escape. No [toString] prints a participant, locator, part
 * name/text or payload byte.
 */

/** Result of one [MmsContentFetcher.fetch]; categories only, no messages. */
sealed interface MmsFetchResult {

    /** Fetched bytes; owned (copied) by the controller on success. */
    class Bytes(val bytes: ByteArray) : MmsFetchResult {
        override fun toString(): String = "Bytes(size=${bytes.size})"
    }

    /** Access was revoked; the controller maps this to UNAVAILABLE. */
    data object AccessRevoked : MmsFetchResult

    /** The fetch was interrupted before completion. */
    data object Interrupted : MmsFetchResult

    /** The fetch was cancelled before completion. */
    data object Cancelled : MmsFetchResult

    /** The fetch failed without a more specific category. */
    data object Failed : MmsFetchResult
}

/**
 * Platform fetch seam, faked in tests. Implementations hand over one
 * part's bytes (or a category) and never throw checked exceptions; a
 * thrown [RuntimeException] is collapsed by the controller to
 * [MmsTransferFailure.FETCH_FAILED] without keeping its message.
 */
interface MmsContentFetcher {
    fun fetch(part: MmsPart): MmsFetchResult
}

/**
 * Registry record for one delivered [InboundMmsMessage]. The same record
 * instance is returned across deliveries and state transitions, so callers
 * can rely on identity. Retained bytes exist only in READY records.
 */
class InboundMmsRecord internal constructor(
    message: InboundMmsMessage,
) {
    var message: InboundMmsMessage = message
        internal set

    private val retained: MutableMap<Int, ByteArray> = mutableMapOf()

    val transferState: InboundMmsTransferState
        get() = message.transferState

    val failure: MmsTransferFailure?
        get() = message.failure

    /** Total retained payload bytes; zero unless READY. */
    val retainedByteCount: Long
        get() = retained.values.sumOf { it.size.toLong() }

    /** A copy of the retained bytes for [sequence], or null. */
    fun bytesForSequence(sequence: Int): ByteArray? =
        retained[sequence]?.copyOf()

    internal fun retainAll(bytesBySequence: Map<Int, ByteArray>) {
        retained.clear()
        for ((sequence, bytes) in bytesBySequence) {
            retained[sequence] = bytes.copyOf()
        }
    }

    internal fun discardRetained() {
        retained.clear()
    }

    override fun toString(): String =
        "InboundMmsRecord(state=$transferState, failure=$failure, " +
            "partCount=${message.parts.size}, retainedByteCount=$retainedByteCount)"
}

/**
 * Synchronized transfer controller. The fetcher is called while holding
 * the lock (mirroring `OutgoingMmsDispatcher`), so a reentrant
 * [cancel]/[interrupt] from inside a fetch is observed before the fetch
 * result is applied and can never be overwritten back to READY.
 */
class MmsTransferController(
    private val fetcher: MmsContentFetcher,
    private val maxPartBytes: Long,
    private val maxMessageBytes: Long,
    private val accessGate: () -> Boolean = { true },
    private val releaseTemp: (InboundMmsMessage) -> Unit = {},
    /** Category-only failure lines; a throwing logger is swallowed safely. */
    private val log: (String) -> Unit = {},
) {
    init {
        require(maxPartBytes > 0) { "part byte cap must be positive" }
        require(maxMessageBytes > 0) { "message byte cap must be positive" }
    }

    private data class DedupeKey(
        val subscriptionId: Int,
        val transactionId: String,
    ) {
        override fun toString(): String =
            "DedupeKey(subscriptionId=$subscriptionId)"
    }

    private val records = mutableMapOf<DedupeKey, InboundMmsRecord>()
    private val tempReleased = mutableSetOf<DedupeKey>()

    /** Register a delivery; a duplicate delivery returns the existing record. */
    @Synchronized
    fun register(message: InboundMmsMessage): InboundMmsRecord {
        val key = DedupeKey(message.subscriptionId, message.transactionId)
        records[key]?.let { return it }
        val record = InboundMmsRecord(message)
        records[key] = record
        return record
    }

    /** Delivery entry point; identical to [register] for de-duplication. */
    @Synchronized
    fun onDelivery(message: InboundMmsMessage): InboundMmsRecord =
        register(message)

    /** The record for one delivery key, or null when never registered. */
    @Synchronized
    fun record(subscriptionId: Int, transactionId: String): InboundMmsRecord? =
        records[DedupeKey(subscriptionId, transactionId)]

    /** All registered records, in registration order. */
    @Synchronized
    fun records(): List<InboundMmsRecord> = records.values.toList()

    /**
     * Explicitly download one registered message. A READY record is
     * returned unchanged without fetching; a closed [accessGate] yields
     * UNAVAILABLE with no fetch attempt; a reentrant call while
     * DOWNLOADING returns the in-flight record unchanged.
     */
    @Synchronized
    fun download(subscriptionId: Int, transactionId: String): InboundMmsRecord? {
        val key = DedupeKey(subscriptionId, transactionId)
        val record = records[key] ?: return null
        return downloadLocked(key, record)
    }

    /** Cancel a pending/in-flight attempt: FAILED(CANCELLED) + temp release. */
    @Synchronized
    fun cancel(subscriptionId: Int, transactionId: String): InboundMmsRecord? =
        terminate(DedupeKey(subscriptionId, transactionId), MmsTransferFailure.CANCELLED)

    /** Interrupt a pending/in-flight attempt: FAILED(INTERRUPTED) + temp release. */
    @Synchronized
    fun interrupt(subscriptionId: Int, transactionId: String): InboundMmsRecord? =
        terminate(DedupeKey(subscriptionId, transactionId), MmsTransferFailure.INTERRUPTED)

    /**
     * Release this record's temp storage (dismiss/role-loss cleanup),
     * invoking [releaseTemp] at most once per record across every path.
     * Returns false when the record is unknown or already released.
     */
    @Synchronized
    fun releaseTemp(subscriptionId: Int, transactionId: String): Boolean {
        val key = DedupeKey(subscriptionId, transactionId)
        val record = records[key] ?: return false
        return releaseTempOnce(key, record)
    }

    /** Drop one record for good, its retained bytes and temp storage included. False when unknown. */
    @Synchronized
    fun forget(subscriptionId: Int, transactionId: String): Boolean {
        val key = DedupeKey(subscriptionId, transactionId)
        val record = records.remove(key) ?: return false
        releaseTempOnce(key, record)
        record.discardRetained()
        tempReleased.remove(key)
        return true
    }

    private fun downloadLocked(key: DedupeKey, record: InboundMmsRecord): InboundMmsRecord {
        val message = record.message
        if (message.transferState == InboundMmsTransferState.READY ||
            message.transferState == InboundMmsTransferState.DOWNLOADING
        ) {
            return record
        }
        if (!accessGate()) {
            record.discardRetained()
            moveTo(record, InboundMmsTransferState.UNAVAILABLE,
                MmsTransferFailure.ACCESS_REVOKED)
            return record
        }
        moveTo(record, InboundMmsTransferState.DOWNLOADING, null)
        val fetched = mutableMapOf<Int, ByteArray>()
        var totalBytes = 0L
        for (sequenced in message.parts) {
            val result = try {
                fetcher.fetch(sequenced.part)
            } catch (_: RuntimeException) {
                fail(record, MmsTransferFailure.FETCH_FAILED, release = false)
                return record
            }
            // A reentrant cancel/interrupt during fetch already settled
            // the record (and released temp exactly once); never overwrite.
            if (record.transferState != InboundMmsTransferState.DOWNLOADING) {
                return record
            }
            when (result) {
                is MmsFetchResult.Bytes -> {
                    val size = result.bytes.size.toLong()
                    if (size > maxPartBytes) {
                        fail(record, MmsTransferFailure.PART_TOO_LARGE, release = false)
                        return record
                    }
                    if (size > maxMessageBytes - totalBytes) {
                        fail(record, MmsTransferFailure.MESSAGE_TOO_LARGE, release = false)
                        return record
                    }
                    fetched[sequenced.sequence] = result.bytes.copyOf()
                    totalBytes += size
                }
                MmsFetchResult.AccessRevoked -> {
                    record.discardRetained()
                    moveTo(record, InboundMmsTransferState.UNAVAILABLE,
                        MmsTransferFailure.ACCESS_REVOKED)
                    return record
                }
                MmsFetchResult.Interrupted -> {
                    fail(record, MmsTransferFailure.INTERRUPTED, release = true)
                    return record
                }
                MmsFetchResult.Cancelled -> {
                    fail(record, MmsTransferFailure.CANCELLED, release = true)
                    return record
                }
                MmsFetchResult.Failed -> {
                    fail(record, MmsTransferFailure.FETCH_FAILED, release = false)
                    return record
                }
            }
        }
        if (record.transferState != InboundMmsTransferState.DOWNLOADING) {
            return record
        }
        record.retainAll(fetched)
        moveTo(record, InboundMmsTransferState.READY, null)
        return record
    }

    private fun terminate(key: DedupeKey, failure: MmsTransferFailure): InboundMmsRecord? {
        val record = records[key] ?: return null
        val state = record.transferState
        if (state == InboundMmsTransferState.PENDING_DOWNLOAD ||
            state == InboundMmsTransferState.DOWNLOADING
        ) {
            fail(record, failure, release = true)
        }
        return record
    }

    private fun fail(
        record: InboundMmsRecord,
        failure: MmsTransferFailure,
        release: Boolean,
    ) {
        record.discardRetained()
        moveTo(record, InboundMmsTransferState.FAILED, failure)
        if (release) {
            val message = record.message
            releaseTempOnce(DedupeKey(message.subscriptionId, message.transactionId), record)
        }
    }

    private fun moveTo(
        record: InboundMmsRecord,
        state: InboundMmsTransferState,
        failure: MmsTransferFailure?,
    ) {
        record.message = record.message.withTransfer(state, failure)
    }

    private fun releaseTempOnce(key: DedupeKey, record: InboundMmsRecord): Boolean {
        if (!tempReleased.add(key)) return false
        try {
            releaseTemp(record.message)
        } catch (e: RuntimeException) {
            // Category-only boundary: a failing cleanup never resurfaces
            // exception text, and the release is still counted once — but
            // the failure is recorded by category instead of vanishing.
            runCatching {
                log("CLEANUP_FAILED category=release_temp error=${e.javaClass.simpleName}")
            }
        }
        return true
    }
}
