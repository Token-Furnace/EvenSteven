package org.evensteven.smsprovider

/**
 * Pure inbound-MMS descriptor parser (issue #42, inbound model-only slice).
 *
 * The parser consumes the adapter's extracted WAP-push header map plus parts
 * already shaped as [MmsPart] and returns either a validated
 * [InboundMmsDescriptor] or a category-only failure. It never opens a
 * locator, reads a payload or touches Android types, and it does not wire a
 * receiver or persist anything.
 *
 * Only the following headers are read (looked up case-insensitively):
 * - `content-type`: required, must be exactly [MMS_CONTENT_TYPE]
 * - `transaction-id`: required, non-blank
 * - `message-id`: required, non-blank
 * - `from`: optional opaque sender id; blank is treated as absent
 * - `to`: optional opaque recipient ids, comma-separated in one value
 *   (several case-variant keys are concatenated); blank entries are dropped
 * - `subscription-id`: optional non-negative integer; a present but
 *   unparseable or negative value is [InboundMmsParseResult.InvalidSubscriptionId]
 * - `delivery-report`: optional flag, absent means false
 * - `read-report`: optional flag, absent means false
 *
 * `from`/`to`/`subscription-id` are optional at this layer for backwards
 * compatibility with descriptors parsed before they existed; converting a
 * descriptor to an [InboundMmsMessage] requires sender and subscription.
 * Part validation reuses [MmsPart] as-is, then applies the conservative
 * [MmsSupportedPartContent] allowlist, then duplicate-locator refusal:
 * one locator identifies one part. Failures carry a category only: no
 * header value, subject, part text, locator or exception message is ever
 * kept or formatted. [InboundMmsDescriptor.toString] omits subject, sender
 * and part content, following the model's no-leak convention.
 */

const val MMS_CONTENT_TYPE: String = "application/vnd.wap.mms-message"

/** Header names consumed by [InboundMmsDescriptorParser.parse]. */
object InboundMmsHeaders {
    const val CONTENT_TYPE = "content-type"
    const val TRANSACTION_ID = "transaction-id"
    const val MESSAGE_ID = "message-id"
    const val FROM = "from"
    const val TO = "to"
    const val SUBSCRIPTION_ID = "subscription-id"
    const val DELIVERY_REPORT = "delivery-report"
    const val READ_REPORT = "read-report"
}

/**
 * Conservative allowlist for inbound part content types. There was no
 * allowlist precedent in [MmsMessage] (it only requires a non-blank MIME
 * type), so this slice defines one deliberately narrowly:
 * exactly `text/plain`, plus any `image/`, `audio/` or `video/` type with
 * a non-blank subtype containing no whitespace, `*` or `/`. Parameters
 * after `;` are ignored and matching is case-insensitive. Everything else
 * -- including `application/` types such as SMIL, other `text/` types,
 * wildcards and malformed types -- is unsupported. Widening this list is
 * a policy decision, not a parser tweak.
 */
object MmsSupportedPartContent {

    fun isSupported(contentType: String): Boolean {
        val mime = contentType.substringBefore(';').trim().lowercase()
        if (mime == "text/plain") return true
        val prefixes = listOf("image/", "audio/", "video/")
        return prefixes.any { prefix ->
            mime.startsWith(prefix) && mime.length > prefix.length &&
                mime.substring(prefix.length).none {
                    it.isWhitespace() || it == '*' || it == '/'
                }
        }
    }
}

/**
 * Validated inbound MMS descriptor: identity, model headers and ordered
 * parts. [senderId] and [subscriptionId] are null only for descriptors
 * parsed from headers that did not carry them (see the parser doc);
 * [InboundMmsMessage.fromDescriptor] refuses such descriptors.
 */
data class InboundMmsDescriptor(
    val transactionId: String,
    val messageId: String,
    val headers: MmsHeaders,
    val parts: List<MmsPart>,
    val senderId: String? = null,
    val subscriptionId: Int? = null,
) {
    init {
        require(transactionId.isNotBlank()) { "transaction id must not be blank" }
        require(messageId.isNotBlank()) { "message id must not be blank" }
        require(senderId == null || senderId.isNotBlank()) {
            "sender id must not be blank when set"
        }
        require(subscriptionId == null || subscriptionId >= 0) {
            "subscription id must not be negative"
        }
        val locations = parts.mapNotNull { it.location }
        require(locations.size == locations.toSet().size) {
            "part locators must be unique"
        }
    }

    override fun toString(): String =
        "InboundMmsDescriptor(transactionId=$transactionId, " +
            "messageId=$messageId, headers=$headers, partCount=${parts.size}, " +
            "senderPresent=${senderId != null}, subscriptionId=$subscriptionId)"
}

/**
 * Result of parsing one inbound MMS descriptor. Every failure is a data
 * object naming only the failing category/field; none carries text.
 */
sealed interface InboundMmsParseResult {
    data class Parsed(val descriptor: InboundMmsDescriptor) : InboundMmsParseResult

    /** Content type header is absent or blank. */
    data object MissingContentType : InboundMmsParseResult

    /** Content type header is present but not exactly [MMS_CONTENT_TYPE]. */
    data object UnsupportedContentType : InboundMmsParseResult

    /** Transaction id header is absent or blank. */
    data object MissingTransactionId : InboundMmsParseResult

    /** Message id header is absent or blank. */
    data object MissingMessageId : InboundMmsParseResult

    /** At least one supplied part fails [MmsPart] validation. */
    data object InvalidPart : InboundMmsParseResult

    /** At least one part's content type is outside [MmsSupportedPartContent]. */
    data object UnsupportedPartContent : InboundMmsParseResult

    /** The subscription-id header is present but unparseable or negative. */
    data object InvalidSubscriptionId : InboundMmsParseResult

    /** Two or more parts share the same non-null locator. */
    data object DuplicatePartLocator : InboundMmsParseResult
}

object InboundMmsDescriptorParser {

    /**
     * Parse [headers] and [parts] into a validated descriptor.
     *
     * Validation order is deterministic: content type presence, content type
     * exact match, transaction id, message id, subscription id, part
     * validation, unsupported part content, duplicate locator. The first
     * failure is returned as a category-only variant.
     */
    fun parse(
        headers: Map<String, String>,
        parts: List<MmsPart>,
    ): InboundMmsParseResult {
        val contentType = headerValue(headers, InboundMmsHeaders.CONTENT_TYPE)
        if (contentType.isNullOrBlank()) {
            return InboundMmsParseResult.MissingContentType
        }
        // MIME type comparison is case-insensitive (RFC 2045); preserve the
        // existing rejection of malformed values with stray whitespace.
        if (!contentType.equals(MMS_CONTENT_TYPE, ignoreCase = true)) {
            return InboundMmsParseResult.UnsupportedContentType
        }

        val transactionId =
            headerValue(headers, InboundMmsHeaders.TRANSACTION_ID)
        if (transactionId.isNullOrBlank()) {
            return InboundMmsParseResult.MissingTransactionId
        }
        val messageId = headerValue(headers, InboundMmsHeaders.MESSAGE_ID)
        if (messageId.isNullOrBlank()) {
            return InboundMmsParseResult.MissingMessageId
        }

        val subscriptionId = headerValue(headers, InboundMmsHeaders.SUBSCRIPTION_ID)
        var parsedSubscriptionId: Int? = null
        if (subscriptionId != null) {
            parsedSubscriptionId = subscriptionId.trim().toIntOrNull()
            if (parsedSubscriptionId == null || parsedSubscriptionId < 0) {
                return InboundMmsParseResult.InvalidSubscriptionId
            }
        }

        for (part in parts) {
            if (!isValidPart(part)) return InboundMmsParseResult.InvalidPart
        }
        for (part in parts) {
            if (!MmsSupportedPartContent.isSupported(part.contentType)) {
                return InboundMmsParseResult.UnsupportedPartContent
            }
        }

        val seenLocations = mutableSetOf<String>()
        for (part in parts) {
            val location = part.location ?: continue
            if (!seenLocations.add(location)) {
                return InboundMmsParseResult.DuplicatePartLocator
            }
        }

        val senderId = headerValue(headers, InboundMmsHeaders.FROM)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val recipientIds = headerValues(headers, InboundMmsHeaders.TO)
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val mmsHeaders = MmsHeaders(
            recipientIds = recipientIds,
            deliveryReport = flag(headers, InboundMmsHeaders.DELIVERY_REPORT),
            readReport = flag(headers, InboundMmsHeaders.READ_REPORT),
        )
        return InboundMmsParseResult.Parsed(
            InboundMmsDescriptor(
                transactionId = transactionId,
                messageId = messageId,
                headers = mmsHeaders,
                parts = parts,
                senderId = senderId,
                subscriptionId = parsedSubscriptionId,
            ),
        )
    }

    private fun headerValue(
        headers: Map<String, String>,
        name: String,
    ): String? {
        headers[name]?.let { return it }
        return headers.entries
            .firstOrNull { it.key.trim().equals(name, ignoreCase = true) }
            ?.value
    }

    /** Every value whose key matches [name] case-insensitively, in map order. */
    private fun headerValues(
        headers: Map<String, String>,
        name: String,
    ): List<String> = headers.entries
        .filter { it.key.trim().equals(name, ignoreCase = true) }
        .map { it.value }

    private fun flag(headers: Map<String, String>, name: String): Boolean {
        val value = headerValue(headers, name)?.trim() ?: return false
        return value.equals("true", ignoreCase = true) || value == "1"
    }

    /**
     * Re-run the existing [MmsPart] validation without new rules. Any
     * IllegalArgumentException is collapsed to false so no exception text
     * crosses the parser boundary.
     */
    private fun isValidPart(part: MmsPart): Boolean =
        try {
            MmsPart(
                type = part.type,
                contentType = part.contentType,
                sizeBytes = part.sizeBytes,
                name = part.name,
                location = part.location,
                text = part.text,
            )
            true
        } catch (_: IllegalArgumentException) {
            false
        }
}
