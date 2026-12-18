package org.evensteven.smsprovider

import java.util.Base64

/**
 * Pure snapshot codec for [OutgoingSmsState] across process death
 * (issue #41 restart seam).
 *
 * Format v2 (line-based, deterministic order — subscription id, then
 * message id, then part index):
 *
 * ```
 * ESMS2
 * <partCount>
 * <subscriptionId> <partIndex> <partState> <failure|-> <base64 messageId> <base64 body|-> <lateReconciled 0|1>
 * ...
 * ```
 *
 * Format v1 is the same lines without the trailing late flag (and the
 * `ESMS1` header); decode still accepts it with the flag false, so
 * snapshots written before the issue #41 late-report gate restore
 * unchanged. Encode always writes v2.
 *
 * `base64` is standard RFC 4648 with padding (UTF-8); it exists only so
 * arbitrary message ids and bodies survive line framing. It is NOT
 * encryption. [OutgoingSmsPart.body] is held by the FSM for the sender,
 * so the codec necessarily carries it for QUEUED parts to dispatch after
 * a restart. Callers MUST store the encoded string only in an encrypted
 * private store (the SipAccountRepository Keystore AES-GCM precedent in
 * the app module) and must never log it. Failure reasons are the existing
 * category-only [OutgoingSmsFailure] names; no recipient or exception
 * text exists in the state to encode.
 *
 * Decode fail-closed contract: any corruption — wrong header, count
 * mismatch, unknown state/failure name, malformed number or base64,
 * duplicate part id, blank message id, trailing data, null input —
 * returns null. Callers treat null as "no restored state" and start
 * empty explicitly; a partial state is never produced.
 *
 * A part encoded as SENDING was in flight when the snapshot was taken,
 * so decode maps it to UNKNOWN with
 * [OutgoingSmsFailure.SENDER_UNCERTAIN], exactly like
 * [OutgoingSmsDispatch.normalizeRestored]. A legacy FAILED part with
 * failure SENDER_ERROR is preserved unchanged (see the enum note);
 * remapping historical failures is not attempted.
 */
object OutgoingSmsSnapshotCodec {

    private const val HEADER = "ESMS2"
    private const val LEGACY_HEADER = "ESMS1"
    private const val EMPTY_FIELD = "-"

    fun encode(state: OutgoingSmsState): String {
        val parts = state.partsBySubscription.values
            .asSequence()
            .flatMap { it.values.asSequence() }
            .sortedWith(
                compareBy<OutgoingSmsPart> { it.subscriptionId }
                    .thenBy { it.id.messageId }
                    .thenBy { it.id.partIndex },
            )
            .toList()
        val lines = mutableListOf(HEADER, parts.size.toString())
        for (part in parts) {
            lines += listOf(
                part.subscriptionId.toString(),
                part.id.partIndex.toString(),
                part.state.name,
                part.failure?.name ?: EMPTY_FIELD,
                encodeField(part.id.messageId),
                encodeField(part.body),
                if (part.lateReconciled) "1" else "0",
            ).joinToString(" ")
        }
        return lines.joinToString("\n")
    }

    fun decode(text: String?): OutgoingSmsState? {
        if (text == null) return null
        return try {
            decodeOrThrow(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeOrThrow(text: String): OutgoingSmsState {
        val lines = text.split("\n")
        require(lines.size >= 2) { "snapshot too short" }
        // v1 (pre-late-flag) snapshots keep decoding with the flag false.
        val legacy = lines[0] == LEGACY_HEADER
        require(legacy || lines[0] == HEADER) { "bad snapshot header" }
        val expectedFields = if (legacy) 6 else 7
        val count = lines[1].toIntOrNull() ?: throw IllegalArgumentException("bad count")
        require(count >= 0) { "negative count" }
        require(lines.size == count + 2) { "count mismatch" }

        val bySubscription = mutableMapOf<Int, MutableMap<OutgoingSmsPartId, OutgoingSmsPart>>()
        val seenIds = mutableSetOf<OutgoingSmsPartId>()
        for (index in 0 until count) {
            val fields = lines[index + 2].split(" ")
            require(fields.size == expectedFields) { "bad part line" }
            val subscriptionId = fields[0].toIntOrNull()
                ?: throw IllegalArgumentException("bad subscription id")
            val partIndex = fields[1].toIntOrNull()
                ?: throw IllegalArgumentException("bad part index")
            val encodedState = OutgoingSmsPartState.valueOf(fields[2])
            val failure = if (fields[3] == EMPTY_FIELD) {
                null
            } else {
                OutgoingSmsFailure.valueOf(fields[3])
            }
            val messageId = decodeField(fields[4])
            val body = decodeField(fields[5])
            val lateReconciled = if (legacy) {
                false
            } else {
                when (fields[6]) {
                    "0" -> false
                    "1" -> true
                    else -> throw IllegalArgumentException("bad late flag")
                }
            }
            // SENDING at snapshot time means in flight at death: unknown.
            val restoredState = if (encodedState == OutgoingSmsPartState.SENDING) {
                OutgoingSmsPartState.UNKNOWN
            } else {
                encodedState
            }
            val restoredFailure = if (encodedState == OutgoingSmsPartState.SENDING) {
                OutgoingSmsFailure.SENDER_UNCERTAIN
            } else {
                failure
            }
            val part = OutgoingSmsPart(
                id = OutgoingSmsPartId(messageId, partIndex),
                subscriptionId = subscriptionId,
                body = body,
                state = restoredState,
                failure = restoredFailure,
                lateReconciled = lateReconciled,
            )
            require(seenIds.add(part.id)) { "duplicate part id" }
            val bound = bySubscription.getOrPut(subscriptionId) { mutableMapOf() }
            bound[part.id] = part
        }
        return OutgoingSmsState(bySubscription)
    }

    private fun encodeField(value: String): String =
        if (value.isEmpty()) {
            EMPTY_FIELD
        } else {
            Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        }

    private fun decodeField(field: String): String =
        if (field == EMPTY_FIELD) {
            ""
        } else {
            String(Base64.getDecoder().decode(field), Charsets.UTF_8)
        }
}
