package org.evensteven.phone.eventlog

/**
 * Every #851 limit in one place (the plan: "limits are constants in one
 * place, lab-tunable via debug settings only").
 *
 * Values are the Steve-agreed defaults from the #851 foundation plan:
 * 30 days AND 20 MB (file size including WAL), whichever comes first;
 * batches of 500 for pruning; a bounded write queue that drops and counts.
 */
object EventLogLimits {
    /** Age cap: rows older than this are pruned first. */
    const val MAX_AGE_MS: Long = 30L * 24 * 60 * 60 * 1000

    /**
     * Size cap in bytes, counted as the database file PLUS its `-wal` file
     * (Steve's decision: "size limit counted as file size including WAL").
     */
    const val MAX_TOTAL_BYTES: Long = 20L * 1024 * 1024

    /** Rows deleted per statement, oldest-first by id. */
    const val PRUNE_BATCH: Int = 500

    /**
     * Bounded writer queue. Diagnostics degrade by dropping, never by
     * blocking a call path; the dropped count is surfaced as a StateFlow.
     */
    const val WRITE_QUEUE_CAPACITY: Int = 256

    /** Bound for `sip_reason_phrase` (peer-controlled text). */
    const val REASON_PHRASE_MAX_CHARS: Int = 120

    /** Bound for `detail` (app-originated free text). */
    const val DETAIL_MAX_CHARS: Int = 120
}
