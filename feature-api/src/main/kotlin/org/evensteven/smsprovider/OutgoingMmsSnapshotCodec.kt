package org.evensteven.smsprovider

import java.util.Base64

/**
 * Pure snapshot codec for [OutgoingMmsState] across process death
 * (issue #42 restart seam).
 *
 * Format v1 (line-based, deterministic order — subscription id, then
 * message id):
 *
 * ```
 * EMMS1
 * <messageCount>
 * <subscriptionId> <base64 messageId> <state> <failure|-> <delivered 1|0>
 *   <read 1|0> <expiryMillis|-1> <base64 subject|-> <recipientCount>
 *   <base64 recipientId>… <partCount>
 *   <partType> <base64 contentType> <sizeBytes> <base64 name|->
 *   <base64 location|-> <base64 text|-> …
 * ```
 *
 * `base64` is standard RFC 4648 with padding (UTF-8); it exists only so
 * arbitrary ids, subjects, MIME types, names, locators and part text
 * survive line framing. It is NOT encryption. The encoded string carries
 * message content (subject, part text, locators) and callers MUST store it
 * only in an encrypted private store (the SipAccountRepository Keystore
 * AES-GCM precedent in the app module) and must never log it.
 *
 * Decode fail-closed contract: any corruption — wrong header, count
 * mismatch, unknown state/failure/type name, malformed number or base64,
 * blank id or recipient, negative size, text on a non-text part, duplicate
 * message id, trailing data, null input — returns null. Callers treat null
 * as "no restored state" and start empty explicitly; a partial state is
 * never produced.
 *
 * A message encoded as SENDING was in flight when the snapshot was taken,
 * so decode maps it to UNKNOWN with [MmsFailure.SENDER_UNCERTAIN],
 * exactly like [OutgoingMmsDispatch.normalizeRestored].
 *
 * Recipients are persisted as [MmsHeaders.recipientIds]; a group is simply
 * more than two recipients ([MmsThreadKey.isGroup]) and needs no special
 * framing here. The issue #42 model carries no retry count or timestamps,
 * so this snapshot has nothing to persist for them — it persists the
 * complete modeled state: id, recipients/group list, subscription id,
 * subject, body (text parts), attachment metadata/MIME/URI/size, state,
 * and delivery/read reports.
 */
object OutgoingMmsSnapshotCodec {

    private const val HEADER = "EMMS1"
    private const val EMPTY_FIELD = "-"
    private const val EXPIRY_NONE = "-1"
    private const val TRUE = "1"
    private const val FALSE = "0"

    /** Encoded size of an empty state: `EMMS1\n0`. */
    fun encode(state: OutgoingMmsState): String {
        val entries = state.messagesBySubscription.entries.asSequence()
            .flatMap { (subscriptionId, bound) ->
                bound.values.map { message -> message to subscriptionId }
            }
            .sortedWith(compareBy({ it.second }, { it.first.id.value }))
            .toList()
        val lines = mutableListOf(HEADER, entries.size.toString())
        for ((message, subscriptionId) in entries) {
            lines += encodeMessage(message, subscriptionId)
        }
        return lines.joinToString("\n")
    }

    private fun encodeMessage(message: OutgoingMmsMessage, subscriptionId: Int): String {
        val fields = mutableListOf<String>()
        fields += subscriptionId.toString()
        fields += encodeField(message.id.value)
        fields += message.state.name
        fields += message.failure?.name ?: EMPTY_FIELD
        fields += if (message.reports.delivered) TRUE else FALSE
        fields += if (message.reports.read) TRUE else FALSE
        fields += message.headers.expiryMillis?.toString() ?: EXPIRY_NONE
        fields += encodeOptional(message.headers.subject)
        fields += message.headers.recipientIds.size.toString()
        fields += message.headers.recipientIds.map { encodeField(it) }
        fields += message.parts.size.toString()
        for (part in message.parts) {
            fields += part.type.name
            fields += encodeField(part.contentType)
            fields += part.sizeBytes.toString()
            fields += encodeOptional(part.name)
            fields += encodeOptional(part.location)
            fields += encodeOptional(part.text)
        }
        return fields.joinToString(" ")
    }

    fun decode(text: String?): OutgoingMmsState? {
        if (text == null) return null
        return try {
            decodeOrThrow(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeOrThrow(text: String): OutgoingMmsState {
        val lines = text.split("\n")
        require(lines.size >= 2) { "snapshot too short" }
        require(lines[0] == HEADER) { "bad snapshot header" }
        val count = lines[1].toIntOrNull()
            ?: throw IllegalArgumentException("bad count")
        require(count >= 0) { "negative count" }
        require(lines.size == count + 2) { "count mismatch" }

        val bySubscription = mutableMapOf<Int, MutableMap<OutgoingMmsMessageId, OutgoingMmsMessage>>()
        val seenIds = mutableSetOf<OutgoingMmsMessageId>()
        for (index in 0 until count) {
            val message = decodeMessage(lines[index + 2])
            require(seenIds.add(message.id)) { "duplicate message id" }
            val bound = bySubscription.getOrPut(message.subscriptionId) { mutableMapOf() }
            bound[message.id] = message
        }
        return OutgoingMmsState(bySubscription)
    }

    private fun decodeMessage(line: String): OutgoingMmsMessage {
        val fields = line.split(" ")
        require(fields.size >= 10) { "bad message line" }
        var pos = 0
        val subscriptionId = fields[pos++].toIntOrNull()
            ?: throw IllegalArgumentException("bad subscription id")
        require(subscriptionId >= 0) { "negative subscription id" }
        val messageId = OutgoingMmsMessageId(decodeField(fields[pos++]))
        val encodedState = OutgoingMmsMessageState.valueOf(fields[pos++])
        val failure = decodeFailure(fields[pos++])
        val delivered = decodeBoolean(fields[pos++])
        val read = decodeBoolean(fields[pos++])
        val expiryMillis = decodeExpiry(fields[pos++])
        val subject = decodeSubject(fields[pos++])
        val recipientCount = fields[pos++].toIntOrNull()
            ?: throw IllegalArgumentException("bad recipient count")
        require(recipientCount >= 0) { "negative recipient count" }
        val recipients = (0 until recipientCount).map { decodeRecipient(fields[pos++]) }
        val partCount = fields[pos++].toIntOrNull()
            ?: throw IllegalArgumentException("bad part count")
        require(partCount >= 0) { "negative part count" }
        val parts = mutableListOf<MmsPart>()
        repeat(partCount) {
            val type = MmsPartType.valueOf(fields[pos++])
            val contentType = decodeField(fields[pos++])
            require(contentType.isNotBlank()) { "blank content type" }
            val sizeBytes = fields[pos++].toLongOrNull()
                ?: throw IllegalArgumentException("bad part size")
            val name = decodeOptional(fields[pos++])
            val location = decodeOptional(fields[pos++])
            val text = decodeOptional(fields[pos++])
            parts += MmsPart(type, contentType, sizeBytes, name, location, text)
        }
        require(fields.size == pos) { "trailing fields" }
        // SENDING at snapshot time means in flight at death: unknown.
        val state = if (encodedState == OutgoingMmsMessageState.SENDING) {
            OutgoingMmsMessageState.UNKNOWN
        } else {
            encodedState
        }
        val restoredFailure = if (encodedState == OutgoingMmsMessageState.SENDING) {
            MmsFailure.SENDER_UNCERTAIN
        } else {
            failure
        }
        return OutgoingMmsMessage(
            id = messageId,
            subscriptionId = subscriptionId,
            headers = MmsHeaders(
                recipientIds = recipients,
                subject = subject,
                expiryMillis = expiryMillis,
                deliveryReport = delivered,
                readReport = read,
            ),
            parts = parts,
            state = state,
            failure = restoredFailure,
            reports = MmsReports(delivered = delivered, read = read),
        )
    }

    private fun decodeFailure(field: String): MmsFailure? =
        if (field == EMPTY_FIELD) null else MmsFailure.valueOf(field)

    private fun decodeBoolean(field: String): Boolean =
        when {
            field == TRUE -> true
            field == FALSE -> false
            else -> throw IllegalArgumentException("bad boolean")
        }

    private fun decodeExpiry(field: String): Long? =
        if (field == EXPIRY_NONE) null
        else field.toLongOrNull() ?: throw IllegalArgumentException("bad expiry")

    private fun decodeSubject(field: String): String? =
        if (field == EMPTY_FIELD) null else decodeField(field)

    private fun decodeRecipient(field: String): String = decodeField(field)

    private fun decodeOptional(field: String): String? =
        if (field == EMPTY_FIELD) null else decodeField(field)

    private fun encodeOptional(value: String?): String =
        if (value == null) EMPTY_FIELD else encodeField(value)

    private fun encodeField(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeField(field: String): String =
        String(Base64.getDecoder().decode(field), Charsets.UTF_8)
}
