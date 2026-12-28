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
 * - Nonce retention floor (#854): nonceTtlMs must exceed 2*maxSkewMs so a replay that
 *   stays skew-valid until accept+2*maxSkewMs is still inside the retention window with
 *   margin (expiry evicts inclusive <= while skew rejects strict <). The default
 *   120_000L at the default 30_000L skew clears the 60s floor; wider-skew wirings must
 *   raise nonceTtlMs (the app wiring passes 150_000L at 60s skew).
 * - requestId is idempotent for identical payloads and conflicts on different payloads.
 * - Emergency-number targets are unconditionally hard-blocked before dispatch.
 * - toString() redacts PII/sensitive material (target, payload, signature).
 * - Cross-restart (#854): when a [HandledCommandStore] is wired, handled-command
 *   identifiers persist on accept and a fresh guard seeds from the store, so a
 *   byte-identical envelope is refused (not re-executed) after a restart inside
 *   the TTL. Reply bodies are never persisted.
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
 *
 * Platform note (#489 W6, observed on emulator-5570 API36): the JDK
 * Ed25519 provider is ABSENT on x86_64 Android emulators
 * (NoSuchAlgorithmException from KeyFactory/Signature). Only in that
 * case this verifier falls back to the pure-Kotlin RFC 8032
 * implementation ([PureEd25519Verifier], KAT-pinned by
 * PureEd25519VerifierTest). Malformed keys/signatures still fail
 * closed on every path; the fallback never accepts what the JDK
 * path would reject for a structural reason (same SPKI prefix and
 * length checks apply).
 */
class Ed25519SignatureVerifier(
    private val publicKeysById: Map<String, ByteArray>,
    private val forcePureFallback: Boolean = false,
) : RemoteControlSignatureVerifier {
    override fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean {
        val encodedKey = publicKeysById[keyId] ?: return false
        if (forcePureFallback) return verifyPure(encodedKey, payload, signatureBase64)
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
        } catch (_: java.security.NoSuchAlgorithmException) {
            verifyPure(encodedKey, payload, signatureBase64)
        } catch (_: java.security.spec.InvalidKeySpecException) {
            // In-app on Android, KeyFactory.getInstance("Ed25519") may
            // resolve to the AndroidKeyStore provider, which refuses
            // X509 import with InvalidKeySpecException (observed on
            // emulator-5580 instrumentation). Same provider-absent
            // situation: pure fallback re-validates prefix + on-curve,
            // so malformed keys still fail closed.
            verifyPure(encodedKey, payload, signatureBase64)
        } catch (_: Exception) {
            // Any malformed key/signature case is a verification failure.
            false
        }
    }

    private fun verifyPure(
        encodedKey: ByteArray,
        payload: ByteArray,
        signatureBase64: String,
    ): Boolean {
        val raw = PureEd25519Verifier.rawKeyFromEncoded(encodedKey) ?: return false
        val sigBytes = try {
            Base64.getDecoder().decode(signatureBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return try {
            PureEd25519Verifier.verify(raw, payload, sigBytes)
        } catch (_: Exception) {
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

    /**
     * Persisted handled-command store corrupt/unreadable at seed (#854 fail-closed):
     * accepts are refused for ANY envelope until the store is repaired and the
     * process restarts (latched at seed; no per-evaluate retry loop).
     */
    data class RejectedStoreUnavailable(val requestId: String) : GuardOutcome() {
        override fun toString(): String = "RejectedStoreUnavailable(requestId=$requestId)"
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
    /**
     * Optional persisted handled-command ledger store (#854). When null (default),
     * ledgers stay purely in-memory: a restart re-executes a byte-identical
     * envelope once (pre-#854 semantics). When supplied, accepted commands
     * persist their ledger identifiers and a fresh guard seeds from the store,
     * so cross-restart replays inside the TTL are refused. A store that throws
     * [HandledCommandStoreUnavailableException] at seed (corrupt/unreadable
     * ledger) latches the guard refuse-accepts fail-closed.
     */
    private val handledCommandStore: HandledCommandStore? = null,
) {
    // Expiries are in the MONOTONIC (elapsedMs) domain, never wall time.
    // expiresAtWallMs is the WALL-clock expiry written at record time, used only to
    // persist/seed the ledger across restart (the monotonic clock resets); in-process
    // expiry is always driven by expiresAtMonoMs (#689, #854).
    private data class NonceEntry(
        val keyId: String,
        val nonce: String,
        val expiresAtMonoMs: Long,
        val expiresAtWallMs: Long,
    )

    private data class IdempotencyEntry(
        val key: String,
        val keyId: String,
        val requestId: String,
        val fingerprint: String,
        val outcome: GuardOutcome,
        val expiresAtMonoMs: Long,
        val expiresAtWallMs: Long,
        /** SHA-256 hex of [fingerprint]; lets a store-seeded entry match without raw payload. */
        val fingerprintDigest: String? = null,
    )

    // Access synchronized on this guard instance for deterministic eviction.
    private val nonceOrder = ArrayDeque<NonceEntry>()
    private val nonceSet = HashSet<String>()
    private val idempotencyOrder = ArrayDeque<IdempotencyEntry>()
    private val idempotencyMap = LinkedHashMap<String, IdempotencyEntry>()

    /**
     * Fail-closed latch (#854): set when the persisted store could not be seeded
     * (corrupt/unreadable ledger). evaluate() then refuses every envelope until
     * the store is repaired and the process restarts; latched at seed only.
     */
    @Volatile
    private var storeFailedClosed: Boolean = false

    init {
        require(maxSkewMs >= 0) { "maxSkewMs must not be negative" }
        require(nonceTtlMs >= 0) { "nonceTtlMs must not be negative" }
        require(idempotencyTtlMs >= 0) { "idempotencyTtlMs must not be negative" }
        require(maxNonceEntries > 0) { "maxNonceEntries must be positive" }
        require(maxIdempotencyEntries > 0) { "maxIdempotencyEntries must be positive" }
        // Seed cross-restart ledger identifiers (expired dropped) so replay
        // protection survives a process restart (#854). A corrupt/unreadable
        // store latches refuse-accepts instead of seeding a silent empty ledger.
        handledCommandStore?.let { seedFromStore(it) }
    }

    /**
     * Validate and reserve an envelope for dispatch.
     *
     * Order is intentional: structural checks -> timestamp -> emergency hard-block ->
     * idempotency lookup -> signature -> nonce replay reservation. Emergency block
     * happens before any dispatch decision and cannot be overridden.
     */
    @Synchronized
    fun evaluate(envelope: RemoteControlEnvelope): GuardOutcome {
        // Fail-closed latch (#854): seeded from a corrupt/unreadable handled-command
        // store, refuse ANY envelope (before structural checks) until the store is
        // repaired and the process restarts; latched at seed, no per-evaluate retry.
        if (storeFailedClosed) {
            return GuardOutcome.RejectedStoreUnavailable(envelope.requestId)
        }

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
        val existing = idempotencyMap[nonceKey(envelope.keyId, envelope.requestId)]
        if (existing != null) {
            return if (fingerprintsEqual(existing, fingerprint)) {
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
        val nonceEntry = NonceEntry(
            envelope.keyId,
            envelope.nonce,
            safeAddMono(monoNow, nonceTtlMs),
            safeAddWall(now, nonceTtlMs),
        )
        nonceOrder.addLast(nonceEntry)
        nonceSet.add(nonceKey)
        evictNonceOverflow()

        val accepted = GuardOutcome.Accepted(envelope)
        val idemKey = nonceKey(envelope.keyId, envelope.requestId)
        val idemEntry = IdempotencyEntry(
            idemKey,
            envelope.keyId,
            envelope.requestId,
            fingerprint,
            accepted,
            safeAddMono(monoNow, idempotencyTtlMs),
            safeAddWall(now, idempotencyTtlMs),
            sha256Hex(fingerprint),
        )
        idempotencyOrder.addLast(idemEntry)
        idempotencyMap[idemKey] = idemEntry
        evictIdempotencyOverflow()

        // Persist handled-command identifiers so a restart seeds the ledgers (#854).
        persistLedger()
        return accepted
    }

    private fun validateStructure(envelope: RemoteControlEnvelope): GuardOutcome? {
        if (envelope.requestId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "requestId blank")
        if (envelope.keyId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "keyId blank")
        if (envelope.action.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "action blank")
        if (envelope.signatureBase64.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "signatureBase64 blank")
        // SAFETY GATE: unparseable target refuses (present targetNumber
        // that normalizes to nothing never reaches dispatch).
        val target = envelope.targetNumber
        if (target != null && normalizeTarget(target).isEmpty()) {
            return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "targetNumber unparseable")
        }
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
                val cur = idempotencyMap[entry.key]
                if (cur === entry) {
                    idempotencyMap.remove(entry.key)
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
            val cur = idempotencyMap[head.key]
            if (cur === head) {
                idempotencyMap.remove(head.key)
            }
        }
    }

    // ------------------------------------------------------------------
    // #854 cross-restart handled-command ledger (identifiers only)
    // ------------------------------------------------------------------

    /** Saturating wall-clock add for persisted expiries (mirrors safeAddMono). */
    private fun safeAddWall(now: Long, ttlMs: Long): Long {
        val r = now + ttlMs
        return if (ttlMs > 0 && r < now) Long.MAX_VALUE else r
    }

    /** Lowercase SHA-256 hex of [s]; null when the digest is unavailable (fail-closed: no match). */
    private fun sha256Hex(s: String): String? = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
        bytes.joinToString("") { it.toInt().and(0xFF).toString(16).padStart(2, '0') }
    }.getOrNull()

    private fun fingerprintsEqual(existing: IdempotencyEntry, freshRaw: String): Boolean =
        existing.fingerprint == freshRaw ||
            (existing.fingerprintDigest != null && existing.fingerprintDigest == sha256Hex(freshRaw))

    /**
     * Seed ledgers from the persisted store (#854). Expired records (wall clock
     * past [expiresAtWallMs]) are dropped; survivors are re-armed in the MONOTONIC
     * domain for the remaining wall TTL, clamped to the configured TTL so a backward
     * wall jump cannot extend the replay window beyond it. Fail-closed: a store
     * failure ([HandledCommandStoreUnavailableException] or any throw) latches
     * refuse-accepts instead of seeding nothing silently (in-memory-only restart
     * semantics would re-execute handled commands on a corrupted ledger).
     */
    private fun seedFromStore(store: HandledCommandStore) {
        val records: List<HandledCommandRecord>
        try {
            records = store.loadRecords()
        } catch (_: HandledCommandStoreUnavailableException) {
            // Fail-closed (#854): corrupt/unreadable ledger latches refuse-accepts.
            storeFailedClosed = true
            return
        } catch (_: Throwable) {
            // Any unexpected store failure latches fail-closed too: an unreadable
            // ledger must never seed a silent empty ledger that re-executes commands.
            storeFailedClosed = true
            return
        }
        val wallNow = clockMs()
        val monoNow = elapsedMs()

        val liveNonces = records
            .filter { it.kind == HandledCommandKind.NONCE && it.expiresAtWallMs > wallNow }
            .sortedBy { it.expiresAtWallMs }
        val nonceSeen = HashSet<String>()
        val nonceDeduped = ArrayList<HandledCommandRecord>()
        for (r in liveNonces) {
            if (nonceSeen.add(nonceKey(r.keyId, r.id))) nonceDeduped += r
        }
        // Cap: drop oldest-expiry excess (mirrors evictNonceOverflow keeping the newest).
        val nonceKeep = nonceDeduped.drop((nonceDeduped.size - maxNonceEntries).coerceAtLeast(0))
        for (r in nonceKeep) {
            val remaining = (r.expiresAtWallMs - wallNow).coerceIn(0, nonceTtlMs)
            nonceOrder.addLast(NonceEntry(r.keyId, r.id, safeAddMono(monoNow, remaining), r.expiresAtWallMs))
            nonceSet.add(nonceKey(r.keyId, r.id))
        }

        val liveIdem = records
            .filter { it.kind == HandledCommandKind.IDEM && it.expiresAtWallMs > wallNow }
            .sortedBy { it.expiresAtWallMs }
        val idemSeen = HashSet<String>()
        val idemDeduped = ArrayList<HandledCommandRecord>()
        for (r in liveIdem) {
            if (idemSeen.add(nonceKey(r.keyId, r.id))) idemDeduped += r
        }
        val idemKeep = idemDeduped.drop((idemDeduped.size - maxIdempotencyEntries).coerceAtLeast(0))
        for (r in idemKeep) {
            val remaining = (r.expiresAtWallMs - wallNow).coerceIn(0, idempotencyTtlMs)
            val stubEnvelope = RemoteControlEnvelope(
                requestId = r.id,
                timestampMs = 0L,
                nonce = "",
                keyId = r.keyId,
                action = "",
                targetNumber = null,
                payloadCanonicalJson = "",
                signatureBase64 = "",
            )
            val key = nonceKey(r.keyId, r.id)
            val entry = IdempotencyEntry(
                key,
                r.keyId,
                r.id,
                r.fingerprintDigest ?: "",
                GuardOutcome.Accepted(stubEnvelope),
                safeAddMono(monoNow, remaining),
                r.expiresAtWallMs,
                r.fingerprintDigest,
            )
            idempotencyOrder.addLast(entry)
            idempotencyMap[key] = entry
        }
    }

    /**
     * Atomically replace the persisted ledger with the current handled-command
     * identifiers (#854). Called once per accepted command inside the guard lock;
     * best-effort (a store failure never breaks dispatch; in-process ledgers stay armed).
     */
    private fun persistLedger() {
        val store = handledCommandStore ?: return
        val records = ArrayList<HandledCommandRecord>(nonceOrder.size + idempotencyMap.size)
        for (e in nonceOrder) {
            records += HandledCommandRecord(HandledCommandKind.NONCE, e.keyId, e.nonce, null, e.expiresAtWallMs)
        }
        val idemValues = idempotencyMap.values.toList()
        val idemCapped = idemValues.drop((idemValues.size - maxIdempotencyEntries).coerceAtLeast(0))
        for (e in idemCapped) {
            records += HandledCommandRecord(
                HandledCommandKind.IDEM,
                e.keyId,
                e.requestId,
                e.fingerprintDigest ?: sha256Hex(e.fingerprint),
                e.expiresAtWallMs,
            )
        }
        runCatching { store.saveRecords(records) }
    }

    companion object {
        // Canonical set (safety gate 2026-12-19): union of the sets the
        // four stacked heads had diverged to, incl. 111 (NZ) and the
        // safety-first 991.
        private val EMERGENCY_NUMBERS = setOf(
            "911", "112", "999", "000", "08", "110", "118", "119", "995", "111", "991",
        )

        /**
         * Normalize a target number for emergency comparison, mirroring
         * the app's own dial normalization (`DialStringNormalizer`:
         * fold every Unicode decimal digit to ASCII, keep only
         * `[0-9+*#,;]`-class characters) so the guard cannot be narrower
         * than the dialer. Steps: strip tel:/sip: scheme, percent-decode
         * `%HH` (SIP user parts arrive encoded), cut `@host`, trim
         * leading pause/wait chars, cut at the first pause/wait char
         * (the dialed prefix connects first), fold Nd digits, keep only
         * `+*`# plus digits, strip leading `+`.
         */
        internal fun normalizeTarget(raw: String?): String {
            if (raw == null) return ""
            var s = raw.trim()
            val lower = s.lowercase()
            // urn:service:sos* check uses raw lowercased prefix (before stripping).
            // but we return normalized for digit-based checks; caller handles urn separately.
            if (lower.startsWith("urn:service:sos")) return "urn:service:sos"

            // strip scheme prefix tel: / sip: / sips: (longest first)
            if (lower.startsWith("sips:")) {
                s = s.substring(5)
            } else if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            // Percent-decode %HH triplets (SIP user parts are encoded;
            // "sip:9%31%31@host" dials 911). A % not followed by two hex
            // digits stays literal (and is dropped by the filter below).
            s = percentDecode(s)
            // strip @host suffix
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            // Leading pause/wait chars must not erase the target
            // (",911" dials 911): trim them, then cut at the first
            // pause/wait char — digits before it connect first, so
            // "911p5" / "911,123" / "911;8135" dial 911.
            s = s.trimStart { it.isWhitespace() || it in ",;!pPwW" }
            val pauseAt = s.indexOfAny(charArrayOf(',', ';', '!', 'p', 'P', 'w', 'W'))
            if (pauseAt >= 0) s = s.substring(0, pauseAt)
            // Fold every Unicode decimal digit (Arabic-Indic, Devanagari,
            // fullwidth, ...) to ASCII — the dialer does the same via
            // Character.getNumericValue — and keep only digits/+/*/#.
            // Everything else (letters, dashes incl. U+2013/U+2212,
            // fullwidth punctuation, brackets, %, FORMAT chars such as
            // U+200B) is dropped, matching the dial filter.
            val sb = StringBuilder(s.length)
            for (c in s) {
                when {
                    Character.getType(c.code) == Character.DECIMAL_DIGIT_NUMBER.toInt() ->
                        sb.append(('0' + Character.getNumericValue(c)).toChar())
                    c == '+' || c == '*' || c == '#' -> sb.append(c)
                    else -> Unit
                }
            }
            s = sb.toString()
            // strip leading +
            while (s.startsWith("+")) s = s.substring(1)
            return s
        }

        /**
         * Pause/wait-separated segments of [raw] after the same
         * scheme/percent/@ extraction as [normalizeTarget]. Segments
         * contain no pause chars by construction.
         */
        private fun pauseSegmentsOf(raw: String?): List<String> {
            if (raw == null) return emptyList()
            var s = raw.trim()
            val lower = s.lowercase()
            if (lower.startsWith("sips:")) {
                s = s.substring(5)
            } else if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            s = percentDecode(s)
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            return s.split(Regex("[,;!pPwW\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        }

        /** Bounded 2-pass %HH decoding: double-encoded forms (%252C) decode too. */
        /**
         * [core] plus its international-prefix remainders. Drop-1 is
         * unconditional (gate settlement: bare "1911" blocks); 00 and
         * 011 prefixes strip one layer, plus a following country-1.
         */
        private fun intlRemainders(core: String): List<String> {
            val out = ArrayList<String>(4)
            out += core
            if (core.startsWith("1")) out += core.drop(1)
            if (core.startsWith("00")) {
                out += core.drop(2)
                if (core.drop(2).startsWith("1")) out += core.drop(3)
            }
            if (core.startsWith("011")) {
                out += core.drop(3)
                if (core.drop(3).startsWith("1")) out += core.drop(4)
            }
            return out
        }

        private fun percentDecode(value: String): String {
            var s = value
            repeat(2) {
                if ('%' !in s) return s
                val sb = StringBuilder(s.length)
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == '%' && i + 2 < s.length) {
                        val hi = Character.digit(s[i + 1], 16)
                        val lo = Character.digit(s[i + 2], 16)
                        if (hi >= 0 && lo >= 0) {
                            sb.append((hi * 16 + lo).toChar())
                            i += 3
                            continue
                        }
                    }
                    sb.append(c)
                    i++
                }
                s = sb.toString()
            }
            return s
        }

        /** Unbypassable emergency-number hard-block. */
        fun isEmergencyTarget(rawTarget: String?): Boolean {
            if (rawTarget == null) return false
            val rawLower = rawTarget.trim().lowercase()
            if (rawLower.startsWith("urn:service:sos")) return true

            // Unparseable target: refuse (gate rule). Null/blank stay
            // false (no target present). Non-blank input that normalizes
            // to nothing is refused UNLESS it is letter-only (a SIP user
            // name like "alice" is not a dial target and must pass;
            // punctuation garbage like "---" is refused).
            if (rawTarget.isBlank()) return false
            val normalized = normalizeTarget(rawTarget)
            if (normalized.isEmpty()) return rawTarget.none { it.isLetter() }
            if (normalized.lowercase().startsWith("urn:service:sos")) return true

            // Percent-encoded forms are strict: if the raw target
            // carried %HH encodings, a decoded emergency-code prefix
            // blocks even with a digit tail ("sip:9%311@h" -> "9111").
            val decoded = percentDecode(rawTarget)
            if (decoded != rawTarget) {
                val decodedCore = normalizeTarget(decoded).trimStart('#', '*')
                if (intlRemainders(decodedCore)
                    .any { cand -> EMERGENCY_NUMBERS.any { cand.substringBefore('#').startsWith(it) } }
                ) {
                    return true
                }
            }

            // Pause-separated segments dial in sequence: "tel:+1,911"
            // reaches 911 after the pause even though the pre-pause
            // prefix is just "+1". If any segment is itself an
            // emergency target, block. Segments contain no pause chars,
            // so the recursion terminates at depth 1.
            val segments = pauseSegmentsOf(rawTarget)
            if (segments.size > 1 && segments.any { isEmergencyTarget(it) }) {
                return true
            }

            // Pause-inside-digits ("9,11", "91,1") dial the rejoined
            // digits on some paths: also compare with every pause/wait
            // and whitespace char removed (conservative, gate fail-closed).
            val rejoined = normalizeTarget(
                rawTarget.replace(Regex("[,;!pPwW\\s]"), "")
            )
            if (rejoined.isNotEmpty() && rejoined != normalized &&
                isEmergencyTarget(rejoined)) {
                return true
            }

            // Leading */# service prefixes do not disguise the number
            // ("#911", "*911#" dial 911 on the dial path).
            val core = normalized.trimStart('#', '*')
            if (core.isEmpty()) return true // unparseable ("***", "#")

            // Candidates: the core itself plus international-prefix
            // remainders. Gate settlement (2026-12-19): bare "1911" is
            // BLOCK — a remote caller loses nothing, a person can still
            // dial it by hand. The 00 prefix ("001911") and 011
            // ("011911", "0111911") dial the emergency number too.
            val candidates = intlRemainders(core)

            for (candidate in candidates) {
                // Extension suffix after '#' is not part of the dialed
                // network number: "9115550100#12" stays allowed.
                val net = candidate.substringBefore('#')
                if (net.isEmpty()) continue
                if (net in EMERGENCY_NUMBERS) return true
                // Emergency code with a non-digit tail ("112abc" — after
                // normalization letters are dropped, so this fires on
                // */# tails): generalized from the old 911-only rule.
                // All-digit tails are long numbers, not emergencies
                // ("9115550100" stays allowed).
                for (code in EMERGENCY_NUMBERS) {
                    if (net.startsWith(code) && net.length > code.length &&
                        net.drop(code.length).any { !it.isDigit() }
                    ) {
                        return true
                    }
                }
            }
            return false
        }
    }
}
