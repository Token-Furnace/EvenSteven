package org.evensteven.smsprovider

/**
 * Pure inbound MMS message model (issue #42 residual slice).
 *
 * This is the transfer-aware counterpart of [InboundMmsDescriptor]: it adds
 * the sender, the explicit subscription, per-part sequence indexes and a
 * per-message transfer state. It holds no payload bytes and no Android
 * types; [MmsTransferController] owns any fetched bytes separately.
 *
 * No-leak convention, stricter than the descriptor's: no [toString] in this
 * file prints a participant id, transaction/message id, part name, locator,
 * part text or payload bytes. The only listing surface for part metadata is
 * [preview], which exposes content type, size and name per part -- and even
 * [MmsPartPreview.toString] omits the name.
 */

/** Transfer state of one [InboundMmsMessage]. */
enum class InboundMmsTransferState {
    /** Delivered to the model; no download has been attempted. */
    PENDING_DOWNLOAD,

    /** A download attempt is in flight (observable only reentrantly). */
    DOWNLOADING,

    /** Every part was fetched within the byte caps and is retained. */
    READY,

    /** The last attempt failed; see [InboundMmsMessage.failure]. */
    FAILED,

    /** Access was revoked before/during the attempt; nothing was fetched. */
    UNAVAILABLE,
}

/** Category-only transfer failure; never carries ids, text or exceptions. */
enum class MmsTransferFailure {
    /** The fetcher reported a generic failure or threw. */
    FETCH_FAILED,

    /** The attempt was interrupted before completion. */
    INTERRUPTED,

    /** The attempt was cancelled before completion. */
    CANCELLED,

    /** Access was revoked (gate closed or fetcher signalled it). */
    ACCESS_REVOKED,

    /** One fetched part exceeded the per-part byte cap. */
    PART_TOO_LARGE,

    /** Fetched parts together exceeded the per-message byte cap. */
    MESSAGE_TOO_LARGE,
}

/**
 * One part with its explicit sequence index. [InboundMmsMessage] requires
 * strictly ascending, distinct sequences; [InboundMmsMessage.create] sorts
 * an unordered input into that order.
 */
data class SequencedMmsPart(
    val sequence: Int,
    val part: MmsPart,
) {
    init {
        require(sequence >= 0) { "part sequence must not be negative" }
    }

    override fun toString(): String =
        "SequencedMmsPart(sequence=$sequence, part=$part)"
}

/**
 * Bounded preview of one part: content type, size and name only. No bytes
 * and no locator are reachable through this projection, and [toString]
 * shows only name presence, never the name itself.
 */
class MmsPartPreview(
    val sequence: Int,
    val contentType: String,
    val sizeBytes: Long,
    val name: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is MmsPartPreview && sequence == other.sequence &&
            contentType == other.contentType && sizeBytes == other.sizeBytes &&
            name == other.name

    override fun hashCode(): Int =
        listOf(sequence, contentType, sizeBytes, name).hashCode()

    override fun toString(): String =
        "MmsPartPreview(sequence=$sequence, contentType=$contentType, " +
            "sizeBytes=$sizeBytes, namePresent=${name != null})"
}

/** Preview projection of this sequenced part. */
fun SequencedMmsPart.preview(): MmsPartPreview =
    MmsPartPreview(sequence, part.contentType, part.sizeBytes, part.name)

/**
 * One inbound MMS message in transfer-aware form.
 *
 * [senderId] and [recipientIds] are opaque ids this core never parses or
 * formats; [participants] is sender followed by recipients, de-duplicated
 * preserving order. [parts] must already be in ascending sequence order
 * (use [create] to sort an unordered input).
 */
class InboundMmsMessage(
    val senderId: String,
    val recipientIds: List<String>,
    val subscriptionId: Int,
    val transactionId: String,
    val messageId: String,
    val parts: List<SequencedMmsPart>,
    val transferState: InboundMmsTransferState = InboundMmsTransferState.PENDING_DOWNLOAD,
    val failure: MmsTransferFailure? = null,
) {
    /** Sender plus recipients, de-duplicated, sender first. */
    val participants: List<String> = (listOf(senderId) + recipientIds).distinct()

    init {
        require(senderId.isNotBlank()) { "sender id must not be blank" }
        require(recipientIds.all { it.isNotBlank() }) {
            "recipient ids must not be blank"
        }
        require(subscriptionId >= 0) { "subscription id must not be negative" }
        require(transactionId.isNotBlank()) { "transaction id must not be blank" }
        require(messageId.isNotBlank()) { "message id must not be blank" }
        require(failure == null || transferState == InboundMmsTransferState.FAILED ||
            transferState == InboundMmsTransferState.UNAVAILABLE) {
            "failure is only recorded for FAILED or UNAVAILABLE"
        }
        for (index in 1 until parts.size) {
            require(parts[index - 1].sequence < parts[index].sequence) {
                "part sequences must be distinct and ascending"
            }
        }
    }

    /** Bounded previews in sequence order; see [MmsPartPreview]. */
    fun preview(): List<MmsPartPreview> = parts.map { it.preview() }

    /** Same message with a new transfer state/failure; parts are unchanged. */
    internal fun withTransfer(
        state: InboundMmsTransferState,
        transferFailure: MmsTransferFailure?,
    ): InboundMmsMessage = InboundMmsMessage(
        senderId = senderId,
        recipientIds = recipientIds,
        subscriptionId = subscriptionId,
        transactionId = transactionId,
        messageId = messageId,
        parts = parts,
        transferState = state,
        failure = transferFailure,
    )

    override fun equals(other: Any?): Boolean =
        other is InboundMmsMessage && senderId == other.senderId &&
            recipientIds == other.recipientIds &&
            subscriptionId == other.subscriptionId &&
            transactionId == other.transactionId &&
            messageId == other.messageId && parts == other.parts &&
            transferState == other.transferState && failure == other.failure

    override fun hashCode(): Int = listOf(
        senderId, recipientIds, subscriptionId, transactionId, messageId,
        parts, transferState, failure,
    ).hashCode()

    override fun toString(): String =
        "InboundMmsMessage(subscriptionId=$subscriptionId, " +
            "participantCount=${participants.size}, partCount=${parts.size}, " +
            "state=$transferState, failure=$failure)"

    companion object {

        /**
         * Build a message, sorting [parts] by sequence. Distinctness is
         * still enforced by the constructor.
         */
        fun create(
            senderId: String,
            recipientIds: List<String>,
            subscriptionId: Int,
            transactionId: String,
            messageId: String,
            parts: List<SequencedMmsPart>,
            transferState: InboundMmsTransferState =
                InboundMmsTransferState.PENDING_DOWNLOAD,
            failure: MmsTransferFailure? = null,
        ): InboundMmsMessage = InboundMmsMessage(
            senderId = senderId,
            recipientIds = recipientIds,
            subscriptionId = subscriptionId,
            transactionId = transactionId,
            messageId = messageId,
            parts = parts.sortedBy { it.sequence },
            transferState = transferState,
            failure = failure,
        )

        /**
         * Convert a parsed [descriptor], or null when it carries no sender
         * or no subscription (legacy headers). Parts keep descriptor order
         * unless [sequences] supplies their indexes; the result is sorted
         * by sequence either way.
         */
        fun fromDescriptor(
            descriptor: InboundMmsDescriptor,
            sequences: List<Int>? = null,
        ): InboundMmsMessage? {
            val senderId = descriptor.senderId ?: return null
            val subscriptionId = descriptor.subscriptionId ?: return null
            require(sequences == null || sequences.size == descriptor.parts.size) {
                "sequence count must match part count"
            }
            val indexes = sequences ?: descriptor.parts.indices.toList()
            return create(
                senderId = senderId,
                recipientIds = descriptor.headers.recipientIds,
                subscriptionId = subscriptionId,
                transactionId = descriptor.transactionId,
                messageId = descriptor.messageId,
                parts = descriptor.parts.mapIndexed { index, part ->
                    SequencedMmsPart(indexes[index], part)
                },
            )
        }
    }
}
