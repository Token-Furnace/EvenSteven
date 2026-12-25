package org.evensteven.phone.sms

import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import android.telephony.SmsMessage
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsinbound.IncomingPart
import org.evensteven.smsinbound.PartOutcome
import org.evensteven.smsinbound.PersistentInboundAssembler
import org.evensteven.smsprovider.SmsRoleGate

/**
 * Inbound SMS delivery adapter (library only; no component declared here).
 *
 * Decodes a `Telephony.Sms.Intents.SMS_DELIVER_ACTION` intent into
 * [IncomingPart]s for the [PersistentInboundAssembler] and
 * hands each part off only while the SMS role is still held. Alert/inbox
 * transaction orchestration is a peer concern: this adapter emits parts
 * and assembly outcomes, never notifications or provider rows.
 *
 * Fail-closed contract:
 * - Wrong action, missing/ambiguous extras, null/empty PDUs, undecodable
 *   PDUs, or an unresolvable subscription refuse the whole delivery
 *   before any part is submitted. Nothing is partially handed off.
 * - The subscription must be explicitly furnished by the protected
 *   broadcast. All supplied subscription aliases must agree; neither
 *   a slot index nor the current default is used as a substitute.
 * - Single-part messages (one PDU, no concat header) get reference -1 /
 *   total 1 / index 0. Multipart segments take reference/total/index only
 *   from a strict GSM concatenation UDH parse of the FULL RAW PDU;
 *   `SmsMessage.userData` strips the UDH on Android and is never used
 *   for segment identity. Multi-PDU deliveries without valid headers
 *   refuse as ambiguous; acceptance never rests on delivery order.
 * - Identical legitimate messages are kept separate by the assembler's
 *   completed-key generation/TTL semantics; identical PDUs replayed in
 *   the same delivery window collapse to DUPLICATE there, not here.
 * - The role gate is checked at entry AND immediately before handoff of
 *   each delivery (TOCTOU close); a loss mid-batch aborts the remainder.
 */
class AndroidInboundSmsAdapter(
    private val roleGate: SmsRoleGate,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Monotonic clock stamped on each part for TTL decisions; defaults to {@link SystemClock#elapsedRealtime}
     * so wall-clock jumps cannot expire pending parts early or stretch their TTLs. */
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    sealed interface DecodeResult {
        data class Parts(val parts: List<IncomingPart>) : DecodeResult
        data class Refused(val reason: String) : DecodeResult
    }

    /** Pure decode of one delivery intent; submits nothing. */
    fun decode(intent: Intent): DecodeResult {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "wrong_action"))
            return DecodeResult.Refused("wrong_action")
        }
        val extras = intent.extras ?: run {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_extras"))
            return DecodeResult.Refused("missing_extras")
        }
        if (extras.get("pdus") == null) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_pdus"))
            return DecodeResult.Refused("missing_pdus")
        }
        if (extras.get("format") != "3gpp") {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "unsupported_pdu_format", "format" to extras.get("format")))
            return DecodeResult.Refused("unsupported_pdu_format")
        }
        // Trusted platform decoder: reads "pdus" (+ "format") itself.
        val messages: Array<SmsMessage> = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (error: Throwable) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = FlightSmsRxRecorder.exceptionFields(error).plus("reason" to "pdu_undecodable"))
            return DecodeResult.Refused("pdu_undecodable")
        } ?: run {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_pdus"))
            return DecodeResult.Refused("missing_pdus")
        }
        if (messages.isEmpty()) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "empty_pdus"))
            return DecodeResult.Refused("empty_pdus")
        }
        val subscriptionId = receivedSubscription(extras)
            ?: run {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "subscription_unresolved"))
                return DecodeResult.Refused("subscription_unresolved")
            }
        val rawPdus = rawPdus(extras) ?: run {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_pdus"))
            return DecodeResult.Refused("missing_pdus")
        }
        if (rawPdus.size != messages.size) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "pdu_count_mismatch", "raw" to rawPdus.size, "messages" to messages.size))
            return DecodeResult.Refused("pdu_count_mismatch")
        }
        val receivedAt = clock()
        val elapsedReceivedAt = elapsedClock()
        // Batch-level identity: every segment of one multipart
        // message shares subscription, sender, reference, total and DCS
        // class, with distinct indexes forming exactly 1..total. Order
        // alone never accepts: account-shape checks run before any part
        // is built, and the assembler still keys on
        // (subscription, sender, reference) with total-conflict poisoning.
        val headers = ArrayList<ConcatHeader?>(messages.size)
        for (raw in rawPdus) {
            headers += try {
                parseRawPdu(raw)
            } catch (malformed: MalformedPdu) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "malformed_pdu:${malformed.reason}", "exception" to malformed.javaClass.name))
                return DecodeResult.Refused("malformed_pdu:${malformed.reason}")
            }
        }
        val multipart = headers.count { it != null }
        if (multipart != 0 && multipart != messages.size) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "mixed_concat_batch", "multipart" to multipart, "messages" to messages.size))
            return DecodeResult.Refused("mixed_concat_batch")
        }
        val senders = messages.map { m ->
            val s = m.originatingAddress ?: run {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_sender"))
                return DecodeResult.Refused("missing_sender")
            }
            if (s.isBlank()) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "blank_sender"))
                return DecodeResult.Refused("blank_sender")
            }
            s
        }
        if (multipart == messages.size) {
            if (senders.toSet().size != 1) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "multipart_sender_mismatch", "senders" to senders.distinct()))
                return DecodeResult.Refused("multipart_sender_mismatch")
            }
            val first = headers[0]!!
            if (headers.any { it!!.reference != first.reference || it.total != first.total ||
                    it.dcsClass != first.dcsClass }) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "multipart_header_mismatch"))
                return DecodeResult.Refused("multipart_header_mismatch")
            }
            // Single-segment batch (total>1): hand the lone part to the
            // assembler; its pending/TTL path owns completion, never order.
            if (messages.size > 1 && first.total != messages.size) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "multipart_total_mismatch", "total" to first.total, "messages" to messages.size))
                return DecodeResult.Refused("multipart_total_mismatch")
            }
            if (messages.size > 1) {
                val indexes = headers.map { it!!.index }.sorted()
                if (indexes != (0 until first.total).toList()) {
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "multipart_index_mismatch", "indexes" to indexes))
                    return DecodeResult.Refused("multipart_index_mismatch")
                }
            } // single-PDU batch: index uniqueness is trivial; assembler owns pending
        }
        val parts = ArrayList<IncomingPart>(messages.size)
        for (i in messages.indices) {
            val message = messages[i]
            val body = message.displayMessageBody ?: message.messageBody
                ?: run {
                    FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "missing_body"))
                    return DecodeResult.Refused("missing_body")
                }
            val header = headers[i]
            if (header != null) {
                parts += IncomingPart(subscriptionId, senders[i], header.reference,
                    header.index, header.total, body, receivedAt, elapsedReceivedAt)
            } else if (messages.size == 1) {
                parts += IncomingPart(subscriptionId, senders[i], -1, 0, 1, body, receivedAt,
                    elapsedReceivedAt)
            } else {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_DECODE_FAILED, f = mapOf("reason" to "ambiguous_multipart"))
                return DecodeResult.Refused("ambiguous_multipart")
            }
        }
        FlightSmsRxRecorder.emit(
            SmsRxCode.DECODED,
            f = mapOf(
                "parts" to parts.map { p ->
                    mapOf("index" to p.partIndex, "total" to p.totalParts, "ref" to p.reference)
                },
            ),
        )
        return DecodeResult.Parts(parts)
    }

    /** Raw PDU bytes from trusted extras ("pdus"); element type is checked. */
    private fun rawPdus(extras: Bundle): List<ByteArray>? {
        val raw = extras.get("pdus") ?: return null
        val array = raw as? Array<*> ?: return null
        if (array.isEmpty()) return null
        val out = ArrayList<ByteArray>(array.size)
        for (e in array) {
            val b = e as? ByteArray ?: return null
            if (b.isEmpty()) return null
            out += b
        }
        return out
    }

    private class MalformedPdu(val reason: String) : Exception(reason)

    private data class ConcatHeader(val reference: Int, val total: Int, val index: Int,
                                    val dcsClass: Int)

    /**
     * Strict GSM SMS-DELIVER PDU header parse from full raw bytes.
     * Returns null only for a valid no-UDH PDU; throws [MalformedPdu]
     * (refuse-whole-batch) for anything truncated, out of bounds, or
     * carrying an unsupported/invalid concatenation element. Body bytes
     * are never interpreted here (platform decoder owns decoding); only
     * lengths already implied by DCS/UDL are bounds-checked.
     */
    private fun parseRawPdu(pdu: ByteArray): ConcatHeader? {
        var pos = 0
        fun need(n: Int, what: String) {
            if (pos < 0 || n < 0 || pos + n > pdu.size) throw MalformedPdu(what)
        }
        fun u8(what: String): Int {
            need(1, what); return pdu[pos++].toInt() and 0xFF
        }
        val scaLen = u8("truncated_sca")
        pos += scaLen; need(0, "truncated_sca")
        val firstOctet = u8("truncated_first_octet")
        if (firstOctet and 0x03 != 0) throw MalformedPdu("unsupported_mti")
        val udhi = firstOctet and 0x40 != 0
        val oaDigits = u8("truncated_oa_len")
        val type = u8("truncated_oa_type")
        if (oaDigits !in 1..20 || type and 0x80 == 0) throw MalformedPdu("invalid_oa")
        val oaOctets = (oaDigits + 1) / 2
        need(oaOctets, "truncated_oa"); pos += oaOctets
        if (type == 0x91 && oaDigits > 0) {
            val last = pdu[pos - 1].toInt() and 0xFF
            if (oaDigits % 2 == 1 && (last and 0xF0) != 0xF0) throw MalformedPdu("oa_filler")
        }
        val pid = u8("truncated_pid")
        if (pid != 0) throw MalformedPdu("unsupported_pid")
        val dcs = u8("truncated_dcs")
        val alphabet = decodeAlphabet(dcs)
        // SMS-DELIVER always carries TP-SCTS (7 octets) after TP-DCS.
        need(7, "truncated_scts"); pos += 7
        val udl = u8("truncated_udl")
        val remaining = pdu.size - pos
        val expectedOctets = if (alphabet == 0) (udl * 7 + 7) / 8 else udl
        if (expectedOctets != remaining || remaining > 140) throw MalformedPdu("ud_length_mismatch")
        if (!udhi) return null
        val udhl = u8("truncated_udhl")
        if (udhl < 2 || udhl + 1 > remaining) throw MalformedPdu("udh_length")
        val udhEnd = pos + udhl // pos now at first IEI; elements fill udhl bytes
        var found: ConcatHeader? = null
        var seenConcat = false
        var off = pos
        while (off < udhEnd) {
            if (off + 2 > udhEnd) throw MalformedPdu("udh_element_truncated")
            val iei = pdu[off].toInt() and 0xFF
            val iel = pdu[off + 1].toInt() and 0xFF
            if (off + 2 + iel > udhEnd) throw MalformedPdu("udh_element_overrun")
            if (iei == 0x00 || iei == 0x08) {
                if (seenConcat) throw MalformedPdu("duplicate_concat")
                seenConcat = true
                val needLen = if (iei == 0x00) 3 else 4
                if (iel != needLen) throw MalformedPdu("concat_length")
                val ref: Int; val total: Int; val seq: Int
                if (iei == 0x00) {
                    ref = pdu[off + 2].toInt() and 0xFF
                    total = pdu[off + 3].toInt() and 0xFF
                    seq = pdu[off + 4].toInt() and 0xFF
                } else {
                    ref = ((pdu[off + 2].toInt() and 0xFF) shl 8) or (pdu[off + 3].toInt() and 0xFF)
                    total = pdu[off + 4].toInt() and 0xFF
                    seq = pdu[off + 5].toInt() and 0xFF
                }
                if (total !in 2..255 || seq !in 1..total) throw MalformedPdu("concat_range")
                found = ConcatHeader(ref, total, seq - 1, alphabet)
            }
            off += 2 + iel
        }
        if (off != udhEnd) throw MalformedPdu("udh_length")
        return found
    }

    /** 0 = GSM 7-bit, 1 = octets, 2 = UCS-2. Unqualified DCS groups fail closed. */
    private fun decodeAlphabet(dcs: Int): Int = when {
        dcs and 0xF8 == 0xF0 -> (dcs shr 2) and 1
        dcs and 0x80 == 0 && dcs and 0x20 == 0 -> ((dcs shr 2) and 3).also {
            if (it == 3) throw MalformedPdu("unsupported_dcs")
        }
        else -> throw MalformedPdu("unsupported_dcs")
    }

    @Suppress("DEPRECATION")
    private fun receivedSubscription(extras: Bundle): Int? {
        var matched: Int? = null
        for (key in listOf(TelephonyManager.EXTRA_SUBSCRIPTION_ID,
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, "subscription")) {
            if (!extras.containsKey(key)) continue
            val raw = when (val field = extras.get(key)) {
                is Int -> field.toLong()
                is Long -> field
                else -> return null
            }
            if (raw !in 0 until SubscriptionManager.DEFAULT_SUBSCRIPTION_ID.toLong()) return null
            val id = raw.toInt()
            if (matched != null && matched != id) return null
            matched = id
        }
        return matched
    }

    /**
     * Full entry point: role check at entry, strict decode, role recheck
     * immediately before handoff. Returns the assembler outcome of the
     * last submitted part, or the refusal/abort reason. Submits parts in
     * delivery order; stops at the first abort/refusal.
     *
     * Clock-domain contract: decoded parts carry monotonic
     * [IncomingPart.elapsedReceivedAt] stamps (from [elapsedClock]). The supplied
     * [assembler] must therefore be constructed with a matching
     * [PersistentInboundAssembler.elapsedClock] (for example
     * `SystemClock::elapsedRealtime`) so that [PersistentInboundAssembler.submit]
     * compares monotonic `elapsedNow` against monotonic part stamps. If the
     * assembler was built without an elapsed clock, it falls back to wall `now`
     * for TTL decisions while the parts carry monotonic stamps, and
     * [InboundAssembly.purge] deletes every pending part on the next submission —
     * multipart delivery never completes. This adapter does not construct the
     * assembler; the caller must honor this contract.
     */
    fun onSmsDeliver(intent: Intent, assembler: PersistentInboundAssembler): AdapterOutcome {
        if (!roleGate.isSmsRoleHeld()) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ROLE_LOST, f = mapOf("reason" to "role_not_held_at_entry"))
            return AdapterOutcome.Refused("role_not_held_at_entry")
        }
        val parts = when (val decoded = decode(intent)) {
            is DecodeResult.Refused -> {
                // decode() already emitted EXIT_DECODE_FAILED for this refusal; the backstop
                // below is suppressed by the one-terminal rule when it did, and records the
                // exit itself if a future decode() refusal ever stops emitting (spec B.5).
                FlightSmsRxRecorder.emit(
                    SmsRxCode.EXIT_DECODE_FAILED,
                    f = mapOf("reason" to decoded.reason),
                )
                return AdapterOutcome.Refused(decoded.reason)
            }
            is DecodeResult.Parts -> decoded.parts
        }
        if (!roleGate.isSmsRoleHeld()) {
            FlightSmsRxRecorder.emit(SmsRxCode.EXIT_ROLE_LOST_MIDWAY, f = mapOf("reason" to "role_lost_before_handoff"))
            return AdapterOutcome.Refused("role_lost_before_handoff")
        }
        var last: PartOutcome? = null
        for (part in parts) {
            val result = assembler.submit(part)
            last = result.outcome
            if (result.outcome == PartOutcome.ABORTED) {
                FlightSmsRxRecorder.emit(SmsRxCode.EXIT_PART_ABORTED, f = mapOf("submitted" to (parts.indexOf(part) + 1)))
                return AdapterOutcome.Aborted(last, submitted = parts.indexOf(part) + 1)
            }
            if (result.outcome == PartOutcome.INVALID || result.outcome == PartOutcome.CONFLICT) {
                FlightSmsRxRecorder.emit(
                    if (result.outcome == PartOutcome.CONFLICT) SmsRxCode.EXIT_PART_CONFLICT else SmsRxCode.EXIT_PART_MISMATCH,
                    f = mapOf("outcome" to result.outcome.toString(), "part_index" to part.partIndex),
                )
                return AdapterOutcome.Rejected(result.outcome, part)
            }
        }
        return AdapterOutcome.HandedOff(last ?: PartOutcome.INVALID, parts.size)
    }

    sealed interface AdapterOutcome {
        data class HandedOff(val lastOutcome: PartOutcome, val partCount: Int) : AdapterOutcome
        data class Aborted(val lastOutcome: PartOutcome, val submitted: Int) : AdapterOutcome
        data class Rejected(val outcome: PartOutcome, val part: IncomingPart) : AdapterOutcome
        data class Refused(val reason: String) : AdapterOutcome
    }
}
