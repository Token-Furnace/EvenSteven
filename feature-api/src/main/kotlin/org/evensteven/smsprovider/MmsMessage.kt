package org.evensteven.smsprovider

/**
 * Pure MMS message model and validation (issue #42, the first MMS slice).
 *
 * No Android imports and no Android types: a part locator is an opaque
 * [String] placeholder for whatever the adapter uses (on Android, the string
 * form of a content Uri), and recipients are opaque ids that this core never
 * parses, formats or resolves.
 *
 * The inbound model lives in [InboundMmsMessage]; this tree still has no
 * inbound receiver, transfer adapter, persistence or alert path, and this
 * slice does not add one.
 *
 * This module has no log channel. Nothing here logs, and the [toString]
 * overrides never print part text, the subject, a part name or a locator.
 */

/** Kind of one MMS part, mirroring the standard MMS part classes. */
enum class MmsPartType {
    TEXT,
    IMAGE,
    AUDIO,
    VIDEO,
    APPLICATION,
}

/**
 * One typed MMS part.
 *
 * - [contentType] is the part's MIME type, for example `text/plain` or
 *   `image/jpeg`. This core only requires it to be non-blank; it never parses
 *   it.
 * - [sizeBytes] is the payload size supplied by the adapter and is the only
 *   size this core accounts. It never opens a locator to measure anything.
 * - [name] is an optional display file name.
 * - [location] is an opaque locator placeholder. On Android the adapter
 *   passes the string form of a content Uri; this core never assumes a
 *   scheme, parses it or reads it.
 * - [text] is the inline content of a [MmsPartType.TEXT] part when the
 *   adapter has it. A text part may instead carry only a [location]. It is
 *   deliberately absent from [toString] so a debug print cannot leak content.
 *   [name] and [location] are likewise absent from [toString]: only their
 *   presence is shown, so a debug print cannot leak a file name or a URI.
 */
data class MmsPart(
    val type: MmsPartType,
    val contentType: String,
    val sizeBytes: Long,
    val name: String? = null,
    val location: String? = null,
    val text: String? = null,
) {
    init {
        require(contentType.isNotBlank()) { "content type must not be blank" }
        require(sizeBytes >= 0) { "part size must not be negative" }
        require(name == null || name.isNotBlank()) { "part name must not be blank" }
        require(location == null || location.isNotBlank()) {
            "part location must not be blank"
        }
        require(text == null || type == MmsPartType.TEXT) {
            "only a text part carries text"
        }
    }

    override fun toString(): String =
        "MmsPart(type=$type, contentType=$contentType, sizeBytes=$sizeBytes, " +
            "namePresent=${name != null}, locationPresent=${location != null})"
}

/**
 * Headers of one MMS message.
 *
 * [recipientIds] are opaque recipient ids (for example adapter-normalized
 * address ids), never formatted numbers; this core only counts them. The
 * optional [subject] is content and is omitted from [toString].
 * [expiryMillis] is passed through to the adapter, which owns whether it is
 * absolute or relative; this core only requires it to be positive when set.
 * [deliveryReport] and [readReport] request the corresponding receipts; the
 * receipts themselves are tracked separately by [OutgoingMmsDispatch].
 */
data class MmsHeaders(
    val recipientIds: List<String>,
    val subject: String? = null,
    val expiryMillis: Long? = null,
    val deliveryReport: Boolean = false,
    val readReport: Boolean = false,
) {
    init {
        require(recipientIds.all { it.isNotBlank() }) {
            "recipient ids must not be blank"
        }
        require(subject == null || subject.isNotBlank()) {
            "subject must not be blank when set"
        }
        require(expiryMillis == null || expiryMillis > 0) {
            "expiry must be positive when set"
        }
    }

    override fun toString(): String {
        val subjectState = if (subject == null) "none" else "set"
        return "MmsHeaders(recipientCount=${recipientIds.size}, " +
            "subject=$subjectState, expiryMillis=$expiryMillis, " +
            "deliveryReport=$deliveryReport, readReport=$readReport)"
    }
}

/**
 * Size and part-count caps for one outgoing MMS.
 *
 * There are deliberately no default values: carrier and device limits
 * differ, so the adapter supplies the real values and this core only applies
 * them.
 */
data class MmsLimits(
    val maxMessageBytes: Long,
    val maxPartBytes: Long,
    val maxParts: Int,
) {
    init {
        require(maxMessageBytes > 0) { "message size cap must be positive" }
        require(maxPartBytes > 0) { "part size cap must be positive" }
        require(maxParts > 0) { "part count cap must be positive" }
    }
}

/**
 * Category-only MMS failure. It never carries text, a recipient id, a
 * locator or an exception message; user-visible copy is mapped from the
 * category elsewhere.
 *
 * The first five categories are produced by [validateMms]; the rest by
 * [OutgoingMmsDispatch].
 */
enum class MmsFailure {
    /** The message has no parts. */
    NO_PARTS,

    /** More parts than [MmsLimits.maxParts]. */
    TOO_MANY_PARTS,

    /** At least one part is larger than [MmsLimits.maxPartBytes]. */
    PART_TOO_LARGE,

    /** The sum of all part sizes is larger than [MmsLimits.maxMessageBytes]. */
    MESSAGE_TOO_LARGE,

    /** The headers name no recipient. */
    NO_RECIPIENTS,

    /** Fresh eligibility was not READY immediately before dispatch. */
    INELIGIBLE,

    /** The resolver does not know the bound subscription. */
    SUBSCRIPTION_UNKNOWN,

    /** The resolver answered for a different subscription than the bound one. */
    SUBSCRIPTION_CHANGED,

    /** The sender reported failure without throwing. */
    SEND_FAILED,

    /**
     * The sender threw; only the category is kept, never the message.
     * Legacy persisted category kept for snapshot compatibility: new code
     * records an ambiguous throw as [SENDER_UNCERTAIN] on an UNKNOWN
     * message, because the send may already have been accepted.
     */
    SENDER_ERROR,

    /**
     * Acceptance is ambiguous: the sender threw or returned
     * [MmsSendResult.Uncertain]. The message is UNKNOWN and is never
     * resent automatically.
     */
    SENDER_UNCERTAIN,
}

/**
 * Result of [validateMms]: every failed cap, in deterministic order, plus the
 * accounted payload sum ([totalBytes], saturated at [Long.MAX_VALUE]).
 * [primaryFailure] is the first failure and is what a dispatch records.
 */
data class MmsValidation(
    val failures: List<MmsFailure>,
    val totalBytes: Long = 0,
) {
    val isValid: Boolean
        get() = failures.isEmpty()

    val primaryFailure: MmsFailure?
        get() = failures.firstOrNull()
}

/**
 * Pure cap validation for one MMS message. It reads only the sizes already
 * supplied on the parts; no locator is opened and no Android type is used.
 *
 * Failure order is fixed: [MmsFailure.NO_PARTS],
 * [MmsFailure.TOO_MANY_PARTS], [MmsFailure.PART_TOO_LARGE],
 * [MmsFailure.MESSAGE_TOO_LARGE], [MmsFailure.NO_RECIPIENTS].
 */
fun validateMms(
    parts: List<MmsPart>,
    headers: MmsHeaders,
    limits: MmsLimits,
): MmsValidation {
    val failures = mutableListOf<MmsFailure>()
    if (parts.isEmpty()) failures += MmsFailure.NO_PARTS
    if (parts.size > limits.maxParts) failures += MmsFailure.TOO_MANY_PARTS
    if (parts.any { it.sizeBytes > limits.maxPartBytes }) {
        failures += MmsFailure.PART_TOO_LARGE
    }
    var total = 0L
    for (part in parts) {
        total = if (part.sizeBytes > Long.MAX_VALUE - total) {
            Long.MAX_VALUE
        } else {
            total + part.sizeBytes
        }
    }
    if (total > limits.maxMessageBytes) failures += MmsFailure.MESSAGE_TOO_LARGE
    if (headers.recipientIds.isEmpty()) failures += MmsFailure.NO_RECIPIENTS
    return MmsValidation(failures, total)
}
