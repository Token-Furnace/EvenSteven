package org.evensteven.phone.data

/**
 * Schema of the encrypted call-history store (#851 step 3, store A).
 *
 * v1: the tables of the old plaintext store. v2: `sip_call_logs.cause` and
 * `call_failures` (#833), `screened_calls` (#957), so that the import of an old
 * plaintext `evensteven.db` has a place for everything any earlier build wrote,
 * and [IMPORT_STATE] for that import.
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

    // #1328 ONE-TIME renumber marker: the row remembers that the
    // renumber-by-wall-time repair ran, written in the same transaction as
    // the renumber itself so an abort rolls both back and the next start
    // retries the repair.
    const val MERGED_CALL_SEQ_FIX = """
        CREATE TABLE IF NOT EXISTS merged_call_seq_fix (
            flag TEXT PRIMARY KEY NOT NULL
        )
    """

    const val MERGED_CALL_SEQ_FIX_FLAG = "renumber-by-time"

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

    /**
     * #834/#1280: the user's own side of a call, saved by an older version and
     * written up after it. `audio_id` names the encrypted file and is NULL once
     * that is not needed; `next_frame` and `resume_ms` say how far the write-up
     * got, `end_ms` is NULL until the file was closed properly. Created each
     * time the store opens, not by an upgrade step: an older build ignores a
     * table it does not know, but refuses a newer [VERSION] and would show no
     * history at all.
     */
    const val NEAR_WRITE_UP = """
        CREATE TABLE IF NOT EXISTS near_write_up (
            call_id    INTEGER PRIMARY KEY,
            state      TEXT    NOT NULL CHECK (state IN ('PENDING','DONE','FAILED')),
            audio_id   TEXT,
            attempts   INTEGER NOT NULL DEFAULT 0,
            next_frame INTEGER NOT NULL DEFAULT 0,
            resume_ms  INTEGER NOT NULL DEFAULT 0,
            end_ms     INTEGER,
            created_ms INTEGER NOT NULL,
            FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
        )
    """

    /**
     * How good a call was, as `CallQualitySummary.encode` writes it: figures and
     * fixed words, no number, name or address. Goes with its call row. Created
     * on every open, for the same reason as [NEAR_WRITE_UP].
     */
    const val CALL_QUALITY = """
        CREATE TABLE IF NOT EXISTS call_quality (
            call_id INTEGER PRIMARY KEY,
            summary TEXT NOT NULL,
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

    // #957: why a call was blocked, matched to its history row by transport
    // and start time. The caller's number is deliberately not stored.
    const val SCREENED_CALLS = """
        CREATE TABLE IF NOT EXISTS screened_calls (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            transport TEXT NOT NULL,
            timestamp_ms INTEGER NOT NULL,
            reason TEXT NOT NULL
        )
    """

    // Telemetry 2 (#851): one row per in-flight SIP call whose connect was
    // observed, so a mid-call process death leaves evidence for the next start.
    const val SIP_CALL_TRACE = """
        CREATE TABLE IF NOT EXISTS sip_call_trace (
            call_id TEXT PRIMARY KEY,
            connected_at_ms INTEGER NOT NULL,
            boot_count INTEGER NOT NULL DEFAULT -1,
            version_code INTEGER NOT NULL DEFAULT -1,
            version_name TEXT,
            remote_number TEXT NOT NULL,
            remote_name TEXT NOT NULL,
            account_id TEXT NOT NULL,
            account_label TEXT NOT NULL,
            direction TEXT NOT NULL,
            name_source TEXT NOT NULL DEFAULT 'UNKNOWN',
            is_incoming INTEGER NOT NULL
        )
    """

    // Telemetry 2 (#851): why a traced call never reached a normal end; cascade keeps pair+row together.
    const val CALL_END_REASON = """
        CREATE TABLE IF NOT EXISTS call_end_reason (
            call_id INTEGER PRIMARY KEY REFERENCES sip_call_logs(id) ON DELETE CASCADE,
            reason TEXT NOT NULL,
            enriched TEXT
        )
    """

    // #833: cellular failure causes (codes and text only, no numbers).
    const val CALL_FAILURES = """
        CREATE TABLE IF NOT EXISTS call_failures (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ended_at_ms INTEGER NOT NULL,
            chain_json TEXT NOT NULL,
            transport TEXT NOT NULL DEFAULT 'CELLULAR'
        )
    """

    /** #833: keeps only the newest failures, so the table stays small. */
    val CALL_FAILURES_TRIM =
        "DELETE FROM call_failures WHERE id NOT IN " +
            "(SELECT id FROM call_failures ORDER BY id DESC LIMIT ${CallFailureJoin.KEEP_LAST_ROWS})"

    /** Flags about importing the old plaintext file. Empty once that is done. */
    const val IMPORT_STATE = """
        CREATE TABLE IF NOT EXISTS legacy_import_state (
            flag TEXT PRIMARY KEY NOT NULL
        )
    """

    /** Creation order: parents before children (FK targets). */
    val CREATE_ALL: List<String> = listOf(
        SIP_CALL_LOGS,
        FAVORITES,
        CALLER_LABELS,
        MERGED_CALL_SEQ,
        TRANSCRIPT_META,
        TRANSCRIPT_SEGMENTS,
        SCREENED_CALLS,
        CALL_FAILURES,
        SIP_CALL_TRACE,
        CALL_END_REASON,
        IMPORT_STATE,
    )

    const val VERSION = 2

    /** Key N upgrades version N to N + 1. */
    val UPGRADES: Map<Int, List<String>> = mapOf(
        1 to listOf(
            "ALTER TABLE sip_call_logs ADD COLUMN cause TEXT",
            SCREENED_CALLS,
            CALL_FAILURES,
            IMPORT_STATE,
        ),
    )

    /** Runs every step in order; a missing step throws, so no version is skipped. */
    fun upgrade(oldVersion: Int, newVersion: Int, execSQL: (String) -> Unit) {
        for (version in oldVersion until newVersion) {
            checkNotNull(UPGRADES[version]) { "no call-history upgrade from $version" }.forEach(execSQL)
        }
    }
}
