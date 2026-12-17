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
 * - `delivery-report`: optional flag, absent means false
 * - `read-report`: optional flag, absent means false
 *
 * Part validation reuses [MmsPart] as-is. Duplicate non-null part locations
 * are refused because one locator identifies one part. Failures carry a
 * category only: no header value, subject, part text, locator or exception
 * message is ever kept or formatted. [InboundMmsDescriptor.toString] omits
 * subject and part content, following the model's no-leak convention.
 */

const val MMS_CONTENT_TYPE: String = "application/vnd.wap.mms-message"

/** Header names consumed by [InboundMmsDescriptorParser.parse]. */
object InboundMmsHeaders {
    const val CONTENT_TYPE = "content-type"
    const val TRANSACTION_ID = "transaction-id"
    const val MESSAGE_ID = "message-id"
    const val DELIVERY_REPORT = "delivery-report"
    const val READ_REPORT = "read-report"
}

/** Validated inbound MMS descriptor: identity, model headers and ordered parts. */
data class InboundMmsDescriptor(
    val transactionId: String,
    val messageId: String,
    val headers: MmsHeaders,
    val parts: List<MmsPart>,
) {
    init {
        require(transactionId.isNotBlank()) { "transaction id must not be blank" }
        require(messageId.isNotBlank()) { "message id must not be blank" }
        val locations = parts.mapNotNull { it.location }
        require(locations.size == locations.toSet().size) {
            "part locators must be unique"
        }
    }

    override fun toString(): String =
        "InboundMmsDescriptor(transactionId=$transactionId, " +
            "messageId=$messageId, headers=$headers, partCount=${parts.size})"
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

    /** Two or more parts share the same non-null locator. */
    data object DuplicatePartLocator : InboundMmsParseResult
}

object InboundMmsDescriptorParser {

    /**
     * Parse [headers] and [parts] into a validated descriptor.
     *
     * Validation order is deterministic: content type presence, content type
     * exact match, transaction id, message id, part validation, duplicate
     * locator. The first failure is returned as a category-only variant.
     */
    fun parse(
        headers: Map<String, String>,
        parts: List<MmsPart>,
    ): InboundMmsParseResult {
        val contentType = headerValue(headers, InboundMmsHeaders.CONTENT_TYPE)
        if (contentType.isNullOrBlank()) {
            return InboundMmsParseResult.MissingContentType
        }
        if (contentType != MMS_CONTENT_TYPE) {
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

        for (part in parts) {
            if (!isValidPart(part)) return InboundMmsParseResult.InvalidPart
        }

        val seenLocations = mutableSetOf<String>()
        for (part in parts) {
            val location = part.location ?: continue
            if (!seenLocations.add(location)) {
                return InboundMmsParseResult.DuplicatePartLocator
            }
        }

        val mmsHeaders = MmsHeaders(
            recipientIds = emptyList(),
            deliveryReport = flag(headers, InboundMmsHeaders.DELIVERY_REPORT),
            readReport = flag(headers, InboundMmsHeaders.READ_REPORT),
        )
        return InboundMmsParseResult.Parsed(
            InboundMmsDescriptor(
                transactionId = transactionId,
                messageId = messageId,
                headers = mmsHeaders,
                parts = parts,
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
