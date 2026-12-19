package org.evensteven.smsprovider

/**
 * Permission-free MMS provider wiring (issue #42 residual slice).
 *
 * This layer connects the pure contracts that already exist —
 * [InboundMmsDescriptor] parsing, [InboundMmsMessage], the
 * [MmsTransferController] and [MmsThreadKey] — into the shape an app
 * adapter feeds and a messages surface renders:
 *
 * - [MmsProviderAdapter] converts one parsed delivery (descriptor plus
 *   optional part sequences, or a directly built message) into a
 *   registered [InboundMmsRecord]. It owns no Android types and no
 *   persistence; a platform adapter (proof flavor today) sources the
 *   descriptor/parts and hands them here.
 * - [FakeMmsProviderAdapter] is the AC1 fake provider: scripted
 *   in-memory deliveries plus a scripted [FakeMmsContentFetcher], so
 *   group/direct threads, duplicate deliveries and transfer failures
 *   can be exercised end-to-end with no carrier, no permissions and
 *   no device.
 * - [MmsThreadRegistry] groups records by [MmsThreadKey]: a group
 *   thread and a direct thread sharing a participant stay distinct,
 *   and every key is `mms:`-namespaced away from SIP thread keys.
 *   MMS records never fall back to SIP: there is no cross-transport
 *   path anywhere in this layer.
 * - [MmsMessageDisplayState] / [displayStateOf] map one record to the
 *   bounded UI state the messages surface renders (AC2): pending
 *   download, downloading, ready, failed or unavailable, with the
 *   single explicit user action each state offers. Previews stay
 *   bounded ([MmsPartPreview]: content type, size, name presence) —
 *   no bytes or locators are reachable through the display model.
 *
 * No-leak convention matches the rest of the module: nothing here
 * logs, and no [toString] prints a participant id, transaction id,
 * part name/locator, part text or payload byte.
 */

/** Converts provider deliveries into transfer-controller records. */
interface MmsProviderAdapter {

    /**
     * Deliver one parsed [descriptor], optionally with explicit part
     * [sequences]. Returns the registered record, or null when the
     * descriptor carries no sender/subscription (legacy headers) —
     * nothing is registered in that case. A duplicate delivery
     * (same subscription + transaction id) returns the existing
     * record untouched and never re-invokes the fetcher.
     */
    fun onDescriptor(
        descriptor: InboundMmsDescriptor,
        sequences: List<Int>? = null,
    ): InboundMmsRecord?

    /** Deliver one already-built inbound message. */
    fun onMessage(message: InboundMmsMessage): InboundMmsRecord
}

/**
 * In-memory fake provider (issue #42 AC1): scripted deliveries into
 * [controller] with a scripted fetcher. Deterministic and
 * permission-free; used by JVM tests and available to proof surfaces
 * that need a simulated carrier feed.
 */
class FakeMmsProviderAdapter(
    private val controller: MmsTransferController,
) : MmsProviderAdapter {

    override fun onDescriptor(
        descriptor: InboundMmsDescriptor,
        sequences: List<Int>?,
    ): InboundMmsRecord? {
        val message = InboundMmsMessage.fromDescriptor(descriptor, sequences)
            ?: return null
        return controller.onDelivery(message)
    }

    override fun onMessage(message: InboundMmsMessage): InboundMmsRecord =
        controller.onDelivery(message)

    /**
     * Build-and-deliver convenience: parts may arrive in any order;
     * [InboundMmsMessage.create] sorts them by sequence.
     */
    fun deliver(
        senderId: String,
        recipientIds: List<String>,
        subscriptionId: Int,
        transactionId: String,
        messageId: String,
        parts: List<SequencedMmsPart>,
    ): InboundMmsRecord = controller.onDelivery(
        InboundMmsMessage.create(
            senderId = senderId,
            recipientIds = recipientIds,
            subscriptionId = subscriptionId,
            transactionId = transactionId,
            messageId = messageId,
            parts = parts,
        ),
    )
}

/**
 * Scripted [MmsContentFetcher]: each fetch consumes the next scripted
 * result (then [fallback]), counting calls so tests can prove
 * duplicate deliveries/downloads never re-fetch.
 */
class FakeMmsContentFetcher(
    results: List<MmsFetchResult> = emptyList(),
    private val fallback: MmsFetchResult = MmsFetchResult.Bytes(ByteArray(0)),
) : MmsContentFetcher {

    private val scripted = ArrayDeque(results)

    var fetchCount: Int = 0
        private set

    /** Script one more result for the next fetch. */
    fun enqueue(result: MmsFetchResult) {
        scripted.addLast(result)
    }

    override fun fetch(part: MmsPart): MmsFetchResult {
        fetchCount++
        return scripted.removeFirstOrNull() ?: fallback
    }

    override fun toString(): String =
        "FakeMmsContentFetcher(fetchCount=$fetchCount, remaining=${scripted.size})"
}

/** One explicit user action a rendered MMS state offers (issue #42 AC2). */
enum class MmsUserAction {
    /** Start the download (PENDING_DOWNLOAD only). */
    DOWNLOAD,

    /** Retry after a failed attempt (FAILED only). */
    RETRY,

    /** No action: downloading, ready, or access unavailable. */
    NONE,
}

/**
 * Bounded display state of one inbound MMS record: transfer state,
 * category-only failure, part previews and the one explicit action.
 * Carries no bytes, locators or participant ids.
 */
class MmsMessageDisplayState(
    val transferState: InboundMmsTransferState,
    val failure: MmsTransferFailure?,
    val previews: List<MmsPartPreview>,
) {
    /** The single explicit action this state offers the user. */
    val primaryAction: MmsUserAction
        get() = when (transferState) {
            InboundMmsTransferState.PENDING_DOWNLOAD -> MmsUserAction.DOWNLOAD
            InboundMmsTransferState.FAILED -> MmsUserAction.RETRY
            InboundMmsTransferState.DOWNLOADING,
            InboundMmsTransferState.READY,
            InboundMmsTransferState.UNAVAILABLE -> MmsUserAction.NONE
        }

    override fun equals(other: Any?): Boolean =
        other is MmsMessageDisplayState && transferState == other.transferState &&
            failure == other.failure && previews == other.previews

    override fun hashCode(): Int = listOf(transferState, failure, previews).hashCode()

    override fun toString(): String =
        "MmsMessageDisplayState(state=$transferState, failure=$failure, " +
            "partCount=${previews.size}, action=$primaryAction)"
}

/** Display state of [record]; previews are the bounded projection. */
fun displayStateOf(record: InboundMmsRecord): MmsMessageDisplayState =
    MmsMessageDisplayState(
        transferState = record.transferState,
        failure = record.failure,
        previews = record.message.preview(),
    )

/**
 * One MMS thread: every record sharing a [MmsThreadKey], in
 * registration order. [toString] prints only the (hash-only) key and
 * counts -- never participants.
 */
class MmsThreadSummary(
    val key: MmsThreadKey,
    val messages: List<InboundMmsRecord>,
) {
    /** Group thread (3+ participants) vs direct (2). */
    val isGroup: Boolean
        get() = key.isGroup

    /** Display state per message, same order as [messages]. */
    fun displayStates(): List<MmsMessageDisplayState> = messages.map(::displayStateOf)

    override fun equals(other: Any?): Boolean =
        other is MmsThreadSummary && key == other.key && messages == other.messages

    override fun hashCode(): Int = listOf(key, messages).hashCode()

    override fun toString(): String =
        "MmsThreadSummary(key=$key, messageCount=${messages.size})"
}

/**
 * Groups [MmsTransferController] records into MMS threads by
 * [MmsThreadKey]. Grouping is by participant *set* on one
 * subscription: order of participants never matters, a different
 * set (or subscription) is a different thread, and a distinct
 * transaction id for the same participants joins the same thread
 * as a later message. Registration order is preserved within and
 * across threads (stable first-appearance order).
 */
class MmsThreadRegistry(
    private val controller: MmsTransferController,
) {

    /** Register one delivery through the controller (dedup applies). */
    fun register(message: InboundMmsMessage): InboundMmsRecord =
        controller.onDelivery(message)

    /** All threads, in first-appearance (registration) order. */
    fun threads(): List<MmsThreadSummary> {
        val byKey = LinkedHashMap<MmsThreadKey, MutableList<InboundMmsRecord>>()
        for (record in controller.records()) {
            val key = MmsThreadKey.fromMessage(record.message)
            byKey.getOrPut(key) { mutableListOf() }.add(record)
        }
        return byKey.map { (key, records) -> MmsThreadSummary(key, records.toList()) }
    }

    /** The thread with canonical [keyValue] (`mms:<sub>:<hash>`), or null. */
    fun thread(keyValue: String): MmsThreadSummary? =
        threads().firstOrNull { it.key.value == keyValue }

    /** Download one message of a thread; see [MmsTransferController.download]. */
    fun download(record: InboundMmsRecord): InboundMmsRecord? =
        controller.download(record.message.subscriptionId, record.message.transactionId)

    override fun toString(): String =
        "MmsThreadRegistry(recordCount=${controller.records().size})"
}
