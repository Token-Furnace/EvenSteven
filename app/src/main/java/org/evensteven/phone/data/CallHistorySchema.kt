package org.evensteven.phone.data

/**
 * Schema v2 of the encrypted call-history store (#851 step 3, store A; v2 is
 * #833: the failure cause of a call).
 *
 * The store starts EMPTY (Steve, 21 Dec: no backwards compatibility, no import
 * of old data): a fresh encrypted database is created at the current version.
 * [UPGRADES] only moves an encrypted v1 file forward. The old plaintext `evensteven.db` is never
 * read (see [LegacyCallHistoryFiles]).
 *
 * Retention is per store and must stay that way: the event log's 30-day /
 * 20 MB pruner only ever deletes `event_log` rows in the eventlog database
 * file. This database has its own file and its own rules - call rows are kept
 * until the user deletes them (Recents shows a bounded window; the store is
 * not pruned by the event log's policy), while `merged_call_seq` keeps its own
 * #609 visible-set prune bound. Do not add an age/size pruner here without a
 * separate decision.
 */
object CallHistorySchema {

    // #609 merged ordering: one persisted unified seq per (source, source_id)
    // call row. `seq` AUTOINCREMENT never reuses a value, so assignment order
    // alone defines the merged order and pruning cannot resurrect an old seq
    // for a different row.
    const val MERGED_CALL_SEQ = """
        CREATE TABLE IF NOT EXISTS merged_call_seq (
            source TEXT NOT NULL,
            source_id INTEGER NOT NULL,
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            UNIQUE(source, source_id)
        )
    """

    // #834 (DESIGN-C 3.1): per-call transcript header. `evidence` is a
    // nullable opaque actual-mode string from the backend (DESIGN-D
    // checkStatus etc.); it is recorded, never parsed into a claim.
    const val TRANSCRIPT_META = """
        CREATE TABLE IF NOT EXISTS sip_call_transcript_meta (
            call_id        INTEGER PRIMARY KEY,
            requested      TEXT,
            actual         TEXT,
            fallback_reason TEXT,
            evidence       TEXT,
            rtf_summary    TEXT,
            gap_count      INTEGER NOT NULL DEFAULT 0,
            segment_count  INTEGER NOT NULL DEFAULT 0,
            truncated      INTEGER NOT NULL DEFAULT 0,
            FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
        )
    """

    // #834 (DESIGN-C 3.1): FINAL and GAP segments only; the CHECKs are the
    // storage-side proof that no partial ever reaches the DB.
    const val TRANSCRIPT_SEGMENTS = """
        CREATE TABLE IF NOT EXISTS sip_call_transcript_segments (
            call_id   INTEGER NOT NULL,
            seq       INTEGER NOT NULL,
            direction TEXT    NOT NULL CHECK (direction IN ('NEAR','FAR')),
            kind      TEXT    NOT NULL CHECK (kind IN ('FINAL','GAP')),
            text      TEXT    NOT NULL DEFAULT '',
            t_ms      INTEGER NOT NULL CHECK (t_ms >= 0),
            end_ms    INTEGER NOT NULL CHECK (end_ms >= t_ms),
            PRIMARY KEY (call_id, seq),
            FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
        )
    """

    const val CALLER_LABELS = """
        CREATE TABLE IF NOT EXISTS caller_labels (
            number_key TEXT PRIMARY KEY NOT NULL,
            label TEXT NOT NULL,
            updated_ms INTEGER NOT NULL
        )
    """

    const val FAVORITES = """
        CREATE TABLE IF NOT EXISTS favorites (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            number TEXT NOT NULL,
            pinned_line_key TEXT NOT NULL
        )
    """

    // `id` stays AUTOINCREMENT: #609 uses persisted insert order as the
    // PRIMARY display order (a backward clock jump must never reorder
    // Recents), and a deleted id must never be reused by a later call.
    const val SIP_CALL_LOGS = """
        CREATE TABLE IF NOT EXISTS sip_call_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            remote_number TEXT NOT NULL,
            remote_name TEXT NOT NULL,
            account_id TEXT NOT NULL,
            account_label TEXT NOT NULL,
            direction TEXT NOT NULL,
            timestamp_ms INTEGER NOT NULL,
            duration_sec INTEGER NOT NULL,
            name_source TEXT NOT NULL DEFAULT 'UNKNOWN',
            cause TEXT
        )
    """

    // #833 cellular failure persistence: cause codes/text only, stored as
    // captured; never a number, name or account. Bounded by the trim.
    const val CALL_FAILURES = """
        CREATE TABLE IF NOT EXISTS call_failures (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ended_at_ms INTEGER NOT NULL,
            chain_json TEXT NOT NULL,
            transport TEXT NOT NULL DEFAULT 'CELLULAR'
        )
    """

    val CALL_FAILURES_TRIM =
        "DELETE FROM call_failures WHERE id NOT IN " +
            "(SELECT id FROM call_failures ORDER BY id DESC LIMIT ${CallFailureJoin.KEEP_LAST_ROWS})"

    /**
     * Statements that move an encrypted store from the key version to the next.
     * 1 -> 2 (#833): main already installed v1 without the cause column; without
     * this step those phones could not open their call history any more.
     */
    val UPGRADES: Map<Int, List<String>> = mapOf(
        1 to listOf("ALTER TABLE sip_call_logs ADD COLUMN cause TEXT", CALL_FAILURES),
    )

    /** Creation order: parents before children (FK targets). */
    val CREATE_ALL: List<String> = listOf(
        SIP_CALL_LOGS,
        FAVORITES,
        CALLER_LABELS,
        MERGED_CALL_SEQ,
        TRANSCRIPT_META,
        TRANSCRIPT_SEGMENTS,
        CALL_FAILURES,
    )
}
