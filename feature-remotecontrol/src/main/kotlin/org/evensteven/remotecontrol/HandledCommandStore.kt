package org.evensteven.remotecontrol

/**
 * Kind of handled-command ledger record (#854 cross-restart replay protection).
 *
 * Wire names (used by file-backed stores): `nonce`, `idem`.
 */
enum class HandledCommandKind {
    NONCE,
    IDEM,
}

/**
 * One handled-command ledger record: IDENTIFIERS ONLY, persisted across a
 * process restart so a byte-identical replayed envelope is refused instead of
 * re-executed (#854).
 *
 * Privacy contract: this record carries no reply bytes (replies can embed screen
 * PII), no envelope target/payload, and no raw idempotency fingerprint (which
 * embeds action/target/payload). The idempotency fingerprint is stored only as
 * its SHA-256 hex digest so same-requestId/different-payload conflicts stay
 * detectable without persisting command content.
 *
 * @param kind which ledger this record belongs to.
 * @param keyId enrolled controller key the command was authenticated with.
 * @param id the ledger identifier: the envelope `nonce` for [HandledCommandKind.NONCE],
 *   the envelope `requestId` for [HandledCommandKind.IDEM].
 * @param fingerprintDigest SHA-256 hex of the idempotency fingerprint, IDEM records only.
 * @param expiresAtWallMs wall-clock ms (epoch) after which the record is expired;
 *   TTL is persisted in the WALL domain because the guard's monotonic clock
 *   resets on restart (elapsedMs does not survive a process restart).
 */
data class HandledCommandRecord(
    val kind: HandledCommandKind,
    val keyId: String,
    val id: String,
    val fingerprintDigest: String? = null,
    val expiresAtWallMs: Long,
)

/**
 * Optional persisted-store seam for the handled-command ledger (#854).
 *
 * The guard defaults to no store (pure in-memory ledgers, pre-#854 restart
 * semantics). When a store is supplied, accepted commands persist their ledger
 * identifiers through it so a fresh guard instance seeded from the store
 * refuses cross-restart replays inside the TTL.
 *
 * Fail-closed load contract (#854): [loadRecords] returns an empty list ONLY for
 * a legitimately empty ledger — file absent, or truly empty (0 bytes). Anything
 * it cannot prove intact (parse failure, truncated JSON, whitespace-only text,
 * IO error other than a missing file) throws
 * [HandledCommandStoreUnavailableException] instead of degrading to empty; the
 * guard latches refuse-accepts on it rather than seeding a silent empty ledger
 * that would re-execute handled commands.
 *
 * Implementations must be safe to call from the guard's evaluate path
 * (file-backed stores: atomic tmp+rename, best-effort).
 */
interface HandledCommandStore {
    /**
     * All persisted records, including already-expired ones; callers drop expired.
     * @throws HandledCommandStoreUnavailableException when the persisted ledger is
     *   corrupt or unreadable (never return a degraded empty list for it).
     */
    fun loadRecords(): List<HandledCommandRecord>

    /** Atomically replace the persisted ledger with [records]. */
    fun saveRecords(records: List<HandledCommandRecord>)
}
