package org.evensteven.phone.eventlog

/** Event families of the one shared log (schema v1; extensible as text). */
enum class EventKind {
    CALL,
    ACCOUNT,
    NETWORK,
    ROUTE_BLUETOOTH_AUDIO,
    TEXT,
    PERMISSION,
    SYSTEM,
}

/** Call direction when the kind has one. */
enum class EventDirection {
    INCOMING,
    OUTGOING,
    NONE,
}

/**
 * Producer-facing event, Android-free. [EventLogRow] is the stored form;
 * this type validates and sanitizes before a row exists.
 *
 * Lane-defined vocabularies ([outcome]) stay closed per kind in code; this
 * foundation slice defines no producer vocabularies yet.
 */
data class EventLogEvent(
    val kind: EventKind,
    val direction: EventDirection? = null,
    val lineRef: String? = null,
    val callId: String? = null,
    val outcome: String? = null,
    val sipCode: Int? = null,
    val sipReasonPhrase: String? = null,
    val q850Cause: Int? = null,
    val androidDisconnectCode: Int? = null,
    val detail: String? = null,
    /**
     * True when [detail] is debug-tier only (dropped when the detail tier is
     * off, i.e. release builds). Default true: the detail field is the
     * verbose tier by definition (#851 Q7).
     */
    val detailIsDebugTier: Boolean = true,
) {
    init {
        require(sipCode == null || sipCode in 100..699) {
            "sipCode must be an RFC 3261 §21 status code (100..699), was $sipCode"
        }
        require(q850Cause == null || q850Cause in 0..127) {
            "q850Cause must be a Q.850 cause value (0..127), was $q850Cause"
        }
    }

    /**
     * Builds the stored row. [detailTierEnabled] comes from the build (debug
     * builds on, release off) so a debug-tier detail never reaches release
     * storage; codes and outcome are always stored.
     */
    fun toRow(
        tsWallMs: Long,
        tsElapsedMs: Long,
        detailTierEnabled: Boolean,
    ): EventLogRow {
        val keepDetail = detail != null && (detailTierEnabled || !detailIsDebugTier)
        return EventLogRow(
            tsWallMs = tsWallMs,
            tsElapsedMs = tsElapsedMs,
            kind = kind.name,
            direction = direction?.name,
            lineRef = lineRef,
            callId = callId,
            outcome = outcome,
            sipCode = sipCode,
            sipReasonPhrase = EventLogSanitizer.sanitizePhrase(sipReasonPhrase),
            q850Cause = q850Cause,
            androidDisconnectCode = androidDisconnectCode,
            detail = if (keepDetail) EventLogSanitizer.sanitizeDetail(detail) else null,
        )
    }

    companion object {
        /**
         * Internal self-test event path (no call/account producer is wired in
         * this slice): proves the storage path end-to-end in tests.
         */
        fun selfTest(detail: String = "eventlog self-test"): EventLogEvent =
            EventLogEvent(kind = EventKind.SYSTEM, outcome = "SELF_TEST", detail = detail)
    }
}
