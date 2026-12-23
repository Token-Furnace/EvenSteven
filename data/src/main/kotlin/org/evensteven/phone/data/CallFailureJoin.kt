package org.evensteven.phone.data

import org.evensteven.phone.model.CallFailureFields
import org.json.JSONObject

/**
 * #833 honest call-failure reporting join vocabulary, pure (Int/Long/String
 * only) so the repository's Android read can be unit-tested on the JVM.
 *
 * Window (review B4 repair): a system CallLog row's DATE is when the call
 * was *placed/started*, and its duration is the connected talk time, so the
 * expected wall-clock end of the row is `DATE + duration` - the remainder
 * between that point and the actual capture end is ring/setup time. A
 * stored failure row annotates an outgoing system row when its [endedAtMs]
 * falls in [expectedEnd - WINDOW_BEFORE_MS, expectedEnd + WINDOW_AFTER_MS]:
 * a small tolerance before the expected end (DATE/duration second-level
 * truncation and callback skew - a capture that ended well before the row
 * even started can never belong to it), and a ring allowance after it
 * (a no-answer attempt can ring well past 60 s before failing, review B4).
 * At most the single nearest failure row per system row annotates;
 * never-connected (durationSec == 0) system rows claim failure rows first.
 * Which stored rows are failures at all (failure-class filter) is the
 * caller's gate - see UnifiedCallLogRepository.annotateOutgoingFailureJoins.
 */
object CallFailureJoin {

    /** Failure may have ended this far before the row's expected end (start + duration). */
    const val WINDOW_BEFORE_MS: Long = 10_000L

    /** Ring/setup allowance: failure may have ended this far after the expected end. */
    const val WINDOW_AFTER_MS: Long = 180_000L

    /** Bounded store keeps the newest 50 failure rows. */
    const val KEEP_LAST_ROWS: Int = 50

    data class StoredCallFailure(
        val id: Long,
        val endedAtMs: Long,
        val chainJson: String,
        val transport: String = "CELLULAR",
    )

    /** Expected wall-clock end of a system row: DATE (start) + talk duration. */
    fun expectedEndMs(row: OutgoingRow): Long = row.rowDateMs + row.durationSec * 1000L

    /** Failure rows whose end falls inside the join window of [row]. */
    fun inWindow(row: OutgoingRow, failures: List<StoredCallFailure>): List<StoredCallFailure> {
        val end = expectedEndMs(row)
        return failures.filter { it.endedAtMs in (end - WINDOW_BEFORE_MS)..(end + WINDOW_AFTER_MS) }
    }

    /**
     * The single nearest failure row for one system row: nearest by
     * |endedAtMs - expectedEnd|, ties broken by the smaller stored id (older
     * capture first, deterministic).
     */
    fun nearest(row: OutgoingRow, failures: List<StoredCallFailure>): StoredCallFailure? {
        val end = expectedEndMs(row)
        return inWindow(row, failures).minWithOrNull(
            compareBy({ abs(it.endedAtMs - end) }, { it.id })
        )
    }

    private fun abs(v: Long): Long = if (v < 0) -v else v

    /** One outgoing system row offered to the join: wall DATE (start) plus talk duration. */
    data class OutgoingRow(
        val rowDateMs: Long,
        val durationSec: Long,
    )

    /**
     * Claims failure rows for outgoing system rows: never-connected
     * (durationSec == 0) rows claim first (list order within the tier), each
     * row takes at most its single nearest failure row, and a failure row
     * already claimed is never reused. Returns claim position -> stored id for
     * the rows that annotate.
     */
    fun claimFailureJoins(
        rows: List<OutgoingRow>,
        failures: List<StoredCallFailure>,
    ): Map<Int, Long> {
        val used = mutableSetOf<Long>()
        val claims = mutableMapOf<Int, Long>()
        val order = rows.indices.sortedWith(
            compareBy({ rows[it].durationSec != 0L }, { it })
        )
        for (idx in order) {
            val available = failures.filter { it.id !in used }
            val nearest = nearest(rows[idx], available) ?: continue
            used.add(nearest.id)
            claims[idx] = nearest.id
        }
        return claims
    }

    /** Decoded cause/chain JSON: fields mirroring core-model CallFailureFields names plus failureVerbatim. */
    data class FailureSnapshot(
        val fields: CallFailureFields,
        val failureVerbatim: String? = null,
    )

    /**
     * Decodes a stored cause/chain JSON blob (nulls omitted, v=1 schema) into
     * [FailureSnapshot]; null when absent/blank/unparseable so legacy NULL
     * cause rows keep today's decode exactly.
     */
    fun decodeFailureSnapshot(json: String?): FailureSnapshot? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        fun intOpt(key: String): Int? = if (obj.has(key) && !obj.isNull(key)) obj.optInt(key) else null
        fun longOpt(key: String): Long? = if (obj.has(key) && !obj.isNull(key)) obj.optLong(key) else null
        fun boolOpt(key: String): Boolean? = if (obj.has(key) && !obj.isNull(key)) obj.optBoolean(key) else null
        fun strOpt(key: String): String? = if (obj.has(key) && !obj.isNull(key)) obj.optString(key) else null
        val fields = CallFailureFields(
            telecomCode = obj.optInt("telecomCode"),
            telecomLabel = strOpt("telecomLabel"),
            telecomDescription = strOpt("telecomDescription"),
            telecomReason = strOpt("telecomReason"),
            telephonyCause = intOpt("telephonyCause"),
            telephonyCauseDefaulted = boolOpt("telephonyCauseDefaulted") ?: false,
            preciseCause = intOpt("preciseCause"),
            preciseCauseDefaulted = boolOpt("preciseCauseDefaulted") ?: false,
            imsCode = intOpt("imsCode"),
            imsExtra = intOpt("imsExtra"),
            imsExtraText = strOpt("imsExtraText"),
            imsAbsent = boolOpt("imsAbsent") ?: true,
            sipStatus = intOpt("sipStatus"),
            sipPhrase = strOpt("sipPhrase"),
            sipReasonProtocol = strOpt("sipReasonProtocol"),
            sipReasonCause = intOpt("sipReasonCause"),
            sipReasonText = strOpt("sipReasonText"),
            provisionalOnly = boolOpt("provisionalOnly") ?: false,
            classKey = strOpt("classKey"),
            endedAtMs = longOpt("endedAtMs") ?: 0L,
            isIncoming = boolOpt("isIncoming") ?: false,
            neverConnected = boolOpt("neverConnected") ?: false,
        )
        return FailureSnapshot(fields, failureVerbatim = strOpt("failureVerbatim"))
    }
}
