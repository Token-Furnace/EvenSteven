package org.evensteven.remotecontrol

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-JVM remote-control envelope verification + replay/idempotency guard.
 *
 * No Android framework imports. No third-party crypto dependencies.
 *
 * Security properties:
 * - Signature is verified over deterministic length-prefixed canonical bytes.
 * - Timestamp skew is enforced relative to an injectable clock.
 * - Nonces are replay-protected per (keyId, nonce) with bounded expiry/eviction.
 * - requestId is idempotent for identical payloads and conflicts on different payloads.
 * - Emergency-number targets are unconditionally hard-blocked before dispatch.
 * - toString() redacts PII/sensitive material (target, payload, signature).
 *
 * Clock domains (#689): two injected clocks, never mixed.
 * - [clockMs] is the WALL clock (`System.currentTimeMillis()` by default). It is used
 *   ONLY for the signature-timestamp skew check against [maxSkewMs] (unchanged bound),
 *   because envelope timestamps are wall-clock stamps from the sender.
 * - [elapsedMs] is the MONOTONIC clock (default: `System.nanoTime()` in millis, the
 *   pure-JVM/JDK equivalent of Android's elapsed-realtime seam used by e.g.
 *   SmsCompleteMessageIntake's `elapsedTime` injection; this module is Android-free,
 *   so `android.os.SystemClock` must not be referenced here). It alone drives nonce
 *   and idempotency expiries/eviction, so a forward wall jump cannot expire entries
 *   early (replay window shrinks) and a backward wall jump cannot immortalise them.
 * Residual: if [elapsedMs] is not injected by a future wiring caller, the nanoTime
 * default already gives the monotonic domain; surfacing any wall-skew hint to the
 * sender is deferred to wiring (rc-integrate owns it), not this library guard.
 */
data class RemoteControlEnvelope(
    val requestId: String,
    val timestampMs: Long,
    val nonce: String,
    val keyId: String,
    val action: String,
    val targetNumber: String? = null,
    val payloadCanonicalJson: String,
    val signatureBase64: String,
) {
    /**
     * Deterministic UTF-8 length-prefixed framing. Each field is encoded as
     * [4-byte big-endian byte length][UTF-8 bytes]. The field count is prefixed
     * so structural changes cannot collide with field content.
     */
    fun canonicalSigningPayload(): ByteArray {
        val fields = listOf(
            requestId,
            timestampMs.toString(),
            nonce,
            keyId,
            action,
            targetNumber ?: "",
            payloadCanonicalJson,
        )
        var total = 4 // field count
        val encoded = ArrayList<ByteArray>(fields.size)
        for (f in fields) {
            val bytes = f.toByteArray(StandardCharsets.UTF_8)
            encoded += bytes
            total += 4 + bytes.size
        }
        val buf = ByteBuffer.allocate(total)
        buf.putInt(fields.size)
        for (bytes in encoded) {
            buf.putInt(bytes.size)
            buf.put(bytes)
        }
        return buf.array()
    }

    override fun toString(): String =
        "RemoteControlEnvelope(requestId=$requestId, timestampMs=$timestampMs, " +
            "nonce=$nonce, keyId=$keyId, action=$action, " +
            "targetNumber=${redact(targetNumber)}, payloadCanonicalJson=<redacted>, " +
            "signatureBase64=<redacted>)"
}

fun interface RemoteControlSignatureVerifier {
    /** Returns true only when [signatureBase64] is a valid signature for [payload] under [keyId]. */
    fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean
}

/**
 * JDK Ed25519 verifier helper (JDK 15+). Accepts an X.509-encoded public key per keyId.
 * Pure JDK - no third-party crypto dependencies.
 */
class Ed25519SignatureVerifier(
    private val publicKeysById: Map<String, ByteArray>,
) : RemoteControlSignatureVerifier {
    override fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean {
        val encodedKey = publicKeysById[keyId] ?: return false
        return try {
            val keySpec = X509EncodedKeySpec(encodedKey)
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(keySpec)
            val sigBytes = try {
                Base64.getDecoder().decode(signatureBase64)
            } catch (_: IllegalArgumentException) {
                return false
            }
            val sig = Signature.getInstance("Ed25519")
            sig.initVerify(publicKey)
            sig.update(payload)
            sig.verify(sigBytes)
        } catch (_: Exception) {
            // Any malformed key/signature/unsupported-provider case is a verification failure.
            false
        }
    }
}

/** Outcome of envelope verification/guard evaluation. */
sealed class GuardOutcome {
    /** Envelope accepted; caller may dispatch exactly once for this request. */
    data class Accepted(val envelope: RemoteControlEnvelope) : GuardOutcome() {
        override fun toString(): String = "Accepted(requestId=${envelope.requestId}, action=${envelope.action})"
    }

    /**
     * Duplicate requestId with identical action/target/payload within TTL.
     * Caller MUST NOT dispatch again; return/use the cached outcome.
     */
    data class DuplicateIdempotent(
        val requestId: String,
        val cachedOutcome: GuardOutcome,
    ) : GuardOutcome() {
        override fun toString(): String =
            "DuplicateIdempotent(requestId=$requestId, cachedOutcome=${cachedOutcome::class.simpleName})"
    }

    /** Duplicate requestId but the action/target/payload differ - reject to prevent confusion. */
    data class IdempotencyConflict(val requestId: String) : GuardOutcome() {
        override fun toString(): String = "IdempotencyConflict(requestId=$requestId)"
    }

    /** Signature invalid or key unknown. */
    data class RejectedInvalidSignature(val requestId: String, val keyId: String) : GuardOutcome() {
        override fun toString(): String = "RejectedInvalidSignature(requestId=$requestId, keyId=$keyId)"
    }

    /** Timestamp outside allowed skew window. */
    data class RejectedTimestampSkew(
        val requestId: String,
        val timestampMs: Long,
        val nowMs: Long,
        val maxSkewMs: Long,
    ) : GuardOutcome() {
        override fun toString(): String =
            "RejectedTimestampSkew(requestId=$requestId, timestampMs=$timestampMs, nowMs=$nowMs, maxSkewMs=$maxSkewMs)"
    }

    /** Nonce blank or already seen for this key within the replay window. */
    data class RejectedNonceReplay(val requestId: String, val keyId: String) : GuardOutcome() {
        override fun toString(): String = "RejectedNonceReplay(requestId=$requestId, keyId=$keyId)"
    }

    /** Target is an emergency number - unconditionally blocked, no override. */
    data class RejectedEmergencyNumber(val requestId: String) : GuardOutcome() {
        // Never include the number.
        override fun toString(): String = "RejectedEmergencyNumber(requestId=$requestId)"
    }

    /** Structural/request field invalid (blank required field etc.). */
    data class RejectedInvalidEnvelope(val requestId: String, val reason: String) : GuardOutcome() {
        override fun toString(): String = "RejectedInvalidEnvelope(requestId=$requestId, reason=$reason)"
    }
}

private fun redact(value: String?): String = if (value == null) "null" else "<redacted>"

class RemoteControlEnvelopeGuard(
    private val verifier: RemoteControlSignatureVerifier,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxSkewMs: Long = 30_000L,
    private val nonceTtlMs: Long = 120_000L,
    private val idempotencyTtlMs: Long = 300_000L,
    private val maxNonceEntries: Int = 10_000,
    private val maxIdempotencyEntries: Int = 10_000,
    /**
     * Monotonic clock for nonce/idempotency TTLs only (see class KDoc). Appended last
     * with a default so existing positional/named callers keep compiling unchanged.
     */
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(maxSkewMs >= 0) { "maxSkewMs must not be negative" }
        require(nonceTtlMs >= 0) { "nonceTtlMs must not be negative" }
        require(idempotencyTtlMs >= 0) { "idempotencyTtlMs must not be negative" }
        require(maxNonceEntries > 0) { "maxNonceEntries must be positive" }
        require(maxIdempotencyEntries > 0) { "maxIdempotencyEntries must be positive" }
    }

    // Expiries are in the MONOTONIC (elapsedMs) domain, never wall time.
    private data class NonceEntry(val keyId: String, val nonce: String, val expiresAtMonoMs: Long)
    private data class IdempotencyEntry(
        val requestId: String,
        val fingerprint: String,
        val outcome: GuardOutcome,
        val expiresAtMonoMs: Long,
    )

    // Access synchronized on this guard instance for deterministic eviction.
    private val nonceOrder = ArrayDeque<NonceEntry>()
    private val nonceSet = HashSet<String>()
    private val idempotencyOrder = ArrayDeque<IdempotencyEntry>()
    private val idempotencyMap = LinkedHashMap<String, IdempotencyEntry>()

    /**
     * Validate and reserve an envelope for dispatch.
     *
     * Order is intentional: structural checks -> timestamp -> emergency hard-block ->
     * idempotency lookup -> signature -> nonce replay reservation. Emergency block
     * happens before any dispatch decision and cannot be overridden.
     */
    @Synchronized
    fun evaluate(envelope: RemoteControlEnvelope): GuardOutcome {
        // Wall clock: skew check ONLY. Monotonic clock: TTL expiry/eviction ONLY.
        val now = clockMs()
        val monoNow = elapsedMs()

        val structural = validateStructure(envelope)
        if (structural != null) return structural

        val skew = envelope.timestampMs - now
        if (skew < -maxSkewMs || skew > maxSkewMs) {
            return GuardOutcome.RejectedTimestampSkew(envelope.requestId, envelope.timestampMs, now, maxSkewMs)
        }

        // Unbypassable emergency hard-block BEFORE any dispatch / idempotent success reuse.
        if (isEmergencyTarget(envelope.targetNumber)) {
            return GuardOutcome.RejectedEmergencyNumber(envelope.requestId)
        }

        evictExpired(monoNow)

        val fingerprint = idempotencyFingerprint(envelope)
        val existing = idempotencyMap[envelope.requestId]
        if (existing != null) {
            return if (existing.fingerprint == fingerprint) {
                GuardOutcome.DuplicateIdempotent(envelope.requestId, existing.outcome)
            } else {
                GuardOutcome.IdempotencyConflict(envelope.requestId)
            }
        }

        val nonceKey = nonceKey(envelope.keyId, envelope.nonce)
        if (envelope.nonce.isBlank() || nonceSet.contains(nonceKey)) {
            return GuardOutcome.RejectedNonceReplay(envelope.requestId, envelope.keyId)
        }

        val verified = try {
            verifier.verify(envelope.keyId, envelope.canonicalSigningPayload(), envelope.signatureBase64)
        } catch (_: Exception) {
            false
        }
        if (!verified) {
            return GuardOutcome.RejectedInvalidSignature(envelope.requestId, envelope.keyId)
        }

        // Reserve nonce only after successful verification (invalid signatures don't burn nonces).
        val nonceEntry = NonceEntry(envelope.keyId, envelope.nonce, safeAddMono(monoNow, nonceTtlMs))
        nonceOrder.addLast(nonceEntry)
        nonceSet.add(nonceKey)
        evictNonceOverflow()

        val accepted = GuardOutcome.Accepted(envelope)
        val idemEntry = IdempotencyEntry(envelope.requestId, fingerprint, accepted, safeAddMono(monoNow, idempotencyTtlMs))
        idempotencyOrder.addLast(idemEntry)
        idempotencyMap[envelope.requestId] = idemEntry
        evictIdempotencyOverflow()

        return accepted
    }

    private fun validateStructure(envelope: RemoteControlEnvelope): GuardOutcome? {
        if (envelope.requestId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "requestId blank")
        if (envelope.keyId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "keyId blank")
        if (envelope.action.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "action blank")
        if (envelope.signatureBase64.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "signatureBase64 blank")
        return null
    }

    private fun idempotencyFingerprint(envelope: RemoteControlEnvelope): String =
        // Length-prefixed to avoid ambiguity.
        listOf(envelope.action, envelope.targetNumber ?: "", envelope.payloadCanonicalJson)
            .joinToString("|") { it.length.toString() + ":" + it }

    private fun nonceKey(keyId: String, nonce: String): String = keyId.length.toString() + ":" + keyId + "|" + nonce

    /** Saturating add for monotonic expiries (mirrors the rate limiter's safeAdd). */
    private fun safeAddMono(now: Long, ttlMs: Long): Long {
        val r = now + ttlMs
        return if (ttlMs > 0 && r < now) Long.MAX_VALUE else r
    }

    private fun evictExpired(monoNow: Long) {
        // Full drain, not head-only (#689 defense): under a correct monotonic
        // clock insertion order implies expiry order, so head-only would be
        // enough — but scanning the whole (bounded) queue keeps expiry correct
        // even if insertion order is ever inverted (e.g. a regressed injected
        // elapsed supplier), where head-only would strand an expired entry
        // behind a live head indefinitely.
        val nonceIt = nonceOrder.iterator()
        while (nonceIt.hasNext()) {
            val entry = nonceIt.next()
            if (entry.expiresAtMonoMs <= monoNow) {
                nonceIt.remove()
                nonceSet.remove(nonceKey(entry.keyId, entry.nonce))
            }
        }
        val idemIt = idempotencyOrder.iterator()
        while (idemIt.hasNext()) {
            val entry = idemIt.next()
            if (entry.expiresAtMonoMs <= monoNow) {
                idemIt.remove()
                // Only remove if it's the same entry (not replaced, though replacement shouldn't happen).
                val cur = idempotencyMap[entry.requestId]
                if (cur === entry) {
                    idempotencyMap.remove(entry.requestId)
                }
            }
        }
    }

    private fun evictNonceOverflow() {
        while (nonceSet.size > maxNonceEntries) {
            val head = nonceOrder.pollFirst() ?: break
            nonceSet.remove(nonceKey(head.keyId, head.nonce))
        }
    }

    private fun evictIdempotencyOverflow() {
        while (idempotencyMap.size > maxIdempotencyEntries) {
            val head = idempotencyOrder.pollFirst() ?: break
            val cur = idempotencyMap[head.requestId]
            if (cur === head) {
                idempotencyMap.remove(head.requestId)
            }
        }
    }

    companion object {
        private val EMERGENCY_NUMBERS = setOf(
            "911", "112", "999", "000", "08", "110", "118", "119", "995",
        )

        /**
         * Normalize a target number for emergency comparison.
         *
         * Strips whitespace, dashes, parens, dots, tel:/sip: prefixes, @host suffixes,
         * leading +, and DTMF/pause chars. Returns the normalized dial string (digits/letters
         * that remain) and also exposes the raw lowercased form for urn:service:sos matching.
         */
        internal fun normalizeTarget(raw: String?): String {
            if (raw == null) return ""
            var s = raw.trim()
            val lower = s.lowercase()
            // urn:service:sos* check uses raw lowercased prefix (before stripping).
            // but we return normalized for digit-based checks; caller handles urn separately.
            if (lower.startsWith("urn:service:sos")) return "urn:service:sos"

            // strip scheme prefix tel: / sip:
            if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            // Drop URI parameters (tel: ...;phone-context=..., sip: ...;user=phone@...,
            // sip: ...?...headers) and DTMF '#' tails: everything from the first
            // ';', '?' or '#' is not part of the dialed number prefix. Fail-closed
            // truncation (ccpump defect on #496): keeping parameter names/values
            // would smuggle emergency numbers past the exact-set check
            // (e.g. "tel:112;phone-context=+1", "112#123").
            val paramCut = listOf(s.indexOf(';'), s.indexOf('?'), s.indexOf('#'))
                .filter { it >= 0 }
                .minOrNull()
            if (paramCut != null) s = s.substring(0, paramCut)
            // strip @host suffix
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            // strip visual separators and dtmf/pause chars and whitespace
            val sb = StringBuilder(s.length)
            for (c in s) {
                when {
                    c.isWhitespace() -> Unit
                    c == '-' || c == '(' || c == ')' || c == '.' -> Unit
                    c == ',' || c == ';' || c == '!' -> Unit // pause/wait
                    c == 'p' || c == 'P' || c == 'w' || c == 'W' -> Unit // pause/wait letters
                    else -> sb.append(c)
                }
            }
            s = sb.toString()
            // strip leading +
            while (s.startsWith("+")) s = s.substring(1)
            return s
        }

        /** Unbypassable emergency-number hard-block. */
        fun isEmergencyTarget(rawTarget: String?): Boolean {
            if (rawTarget == null) return false
            val rawLower = rawTarget.trim().lowercase()
            if (rawLower.startsWith("urn:service:sos")) return true

            val normalized = normalizeTarget(rawTarget)
            if (normalized.isEmpty()) return false
            if (normalized.lowercase().startsWith("urn:service:sos")) return true
            if (normalized in EMERGENCY_NUMBERS) return true

            // 911 with trailing non-digits (e.g. "911abc" after normalization keeps letters).
            if (normalized.startsWith("911") && normalized.length > 3) {
                val tail = normalized.substring(3)
                // "9115550100" (all digits after 911) is NOT an emergency per requirement.
                // "911-with-trailing-non-digits" IS an emergency.
                val tailHasNonDigit = tail.any { !it.isDigit() }
                if (tailHasNonDigit) return true
            }
            return false
        }
    }
}
