package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord

/**
 * Plain projection of one Android CallLog.Calls row.
 *
 * Deliberately free of Cursor/Android types so the provider-type mapping is a
 * pure JVM test. [providerType] is the raw CallLog.Calls.TYPE integer and
 * [lineId]/[lineLabel] are already resolved by the caller.
 */
data class SystemCallLogRow(
    val systemCallLogId: Long,
    val number: String,
    val cachedName: String,
    val providerType: Int,
    val timestampMs: Long,
    val durationSec: Long,
    val lineId: CallLineId?,
    val lineLabel: String,
    /** Raw CallLog.Calls.NUMBER_PRESENTATION; defaults to ALLOWED for legacy/test rows. */
    val numberPresentation: Int = SystemCallLogMapper.Presentation.ALLOWED
)

/**
 * Plain projection of one persisted sip_call_logs row.
 *
 * The SIP schema stores [storedDirection] and, since DB v3, [nameSource];
 * [CallOutcome] is never serialized, so legacy SIP history decodes with the
 * outcome defaulted. [nameSource] is appended last with an UNKNOWN default
 * so existing constructions (including positional ones) keep compiling, and
 * pre-v3 rows decode as UNKNOWN rather than inventing provenance. Since DB
 * v5 [cause] carries the failure-snapshot JSON, appended last with a null
 * default so legacy/pre-v5 rows (and every existing construction) decode
 * without failure fields exactly as before.
 */
data class SipCallLogRow(
    val id: Long,
    val remoteNumber: String,
    val remoteName: String,
    val accountId: String,
    val storedDirection: String,
    val timestampMs: Long,
    val durationSec: Long,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    /**
     * #833 cause carry: compact failure-snapshot JSON (null when absent).
     * Additive defaulted last so existing constructions (including positional
     * ones) keep compiling; legacy NULL cause decodes exactly as before.
     */
    val cause: String? = null,
    /** #846: negotiated video flag; null = not recorded (older rows). */
    val isVideo: Boolean? = null
)

/**
 * Pure row -> domain mapping shared by the system CallLog and local SIP reads.
 *
 * Provider types mirror android.provider.CallLog.Calls values without
 * importing Android, so no Android type leaks into the mapping. Direction and
 * outcome are both derived from the provider type alone: no screening reason
 * is ever invented here, and duration never reclassifies a provider row.
 */
object SystemCallLogMapper {

    /** android.provider.CallLog.Calls.NUMBER_PRESENTATION values (issue #37). */
    object Presentation {
        const val ALLOWED = 1
        const val RESTRICTED = 2
        const val UNKNOWN = 3
        // CallLog.Calls values (verified against android-35): PAYPHONE=4,
        // UNAVAILABLE=5 — note this differs from TelecomManager ordering.
        const val PAYPHONE = 4
        const val UNAVAILABLE = 5

        /** Presentations under which the provider number must not be shown or labelled. */
        fun hidesNumber(presentation: Int): Boolean =
            presentation == RESTRICTED || presentation == UNAVAILABLE || presentation == PAYPHONE

        /**
         * Stable label key (#20 slice 2): the constant name for labelled
         * presentations, null for ALLOWED and unrecognized ints (no label is
         * invented); app-side resolver maps the key to the localized string.
         */
        fun labelKey(presentation: Int): String? = when (presentation) {
            RESTRICTED -> "RESTRICTED"
            UNKNOWN -> "UNKNOWN"
            PAYPHONE -> "PAYPHONE"
            UNAVAILABLE -> "UNAVAILABLE"
            else -> null
        }
    }

    /**
     * Sentinel numbers some providers write for withheld calls ("-1" unknown,
     * "-2"/"-3" restricted/private on various OEMs). They are not dialable
     * numbers: many withheld rows would otherwise share one canonical label
     * bucket ("1") and get a label affordance.
     */
    fun isHiddenNumber(number: String): Boolean =
        number.trim() in HIDDEN_NUMBER_SENTINELS

    /**
     * Whether [number] may carry a personal caller label (issue #37): a
     * visible, non-sentinel number. Single gate shared by the label join
     * ([applyPersonalLabel]) and the Recents
     * affordance, so withheld rows are excluded at both layers.
     */
    fun isEligibleLabelNumber(number: String): Boolean =
        number.isNotBlank() && !isHiddenNumber(number)

    private val HIDDEN_NUMBER_SENTINELS = setOf("-1", "-2", "-3")

    /** android.provider.CallLog.Calls.TYPE values understood by the mapper. */
    object ProviderType {
        const val INCOMING = 1
        const val OUTGOING = 2
        const val MISSED = 3
        const val VOICEMAIL = 4
        const val REJECTED = 5
        const val BLOCKED = 6
        const val ANSWERED_EXTERNALLY = 7
    }

    fun directionFor(providerType: Int): CallDirection = when (providerType) {
        ProviderType.INCOMING -> CallDirection.INCOMING
        ProviderType.OUTGOING -> CallDirection.OUTGOING
        ProviderType.MISSED -> CallDirection.MISSED
        ProviderType.REJECTED -> CallDirection.REJECTED
        ProviderType.BLOCKED -> CallDirection.BLOCKED
        ProviderType.ANSWERED_EXTERNALLY -> CallDirection.ANSWERED_ELSEWHERE
        ProviderType.VOICEMAIL -> CallDirection.VOICEMAIL
        else -> CallDirection.UNKNOWN
    }

    /**
     * Disposition preserved alongside [CallDirection].
     *
     * INCOMING/OUTGOING rows are calls the provider recorded as handled, so
     * they are [CallOutcome.ANSWERED] even when duration is zero: duration is
     * never used to invent a missed call. MISSED/REJECTED/BLOCKED carry only
     * the provider's own type. VOICEMAIL and unsupported types stay
     * [CallOutcome.UNKNOWN] rather than guessing a disposition.
     */
    fun outcomeFor(providerType: Int): CallOutcome = when (providerType) {
        ProviderType.INCOMING,
        ProviderType.OUTGOING,
        ProviderType.ANSWERED_EXTERNALLY -> CallOutcome.ANSWERED
        ProviderType.MISSED -> CallOutcome.MISSED
        ProviderType.REJECTED -> CallOutcome.REJECTED
        ProviderType.BLOCKED -> CallOutcome.BLOCKED
        else -> CallOutcome.UNKNOWN
    }

    /**
     * [noIdentityLabel] is the localized label for a row with no showable
     * identity (issue #29 AC2). The :data module is Android-free, so the
     * :app caller resolves it from resources and injects it: under a hiding
     * presentation the presentation's own label (e.g. "Private number"),
     * otherwise the generic unknown label. The mapper never hardcodes
     * display wording.
     */
    fun mapSystemRow(
        row: SystemCallLogRow,
        noIdentityLabel: String,
    ): UnifiedCallRecord {
        // Presentation-aware (issue #37 follow-up): under a hiding
        // presentation the provider number (even if populated) and any
        // cached name are identity the caller withheld — never surface
        // them, and the blank result keeps the row label-ineligible.
        // Sentinel numbers are hidden the same way. UNKNOWN/unrecognized
        // presentations fail open (number shown) as before.
        val presentationHides = Presentation.hidesNumber(row.numberPresentation)
        val visibleNumber = if (presentationHides || isHiddenNumber(row.number)) "" else row.number
        return UnifiedCallRecord(
        uniqueKey = "cell_${row.systemCallLogId}",
        systemCallLogId = row.systemCallLogId,
        transportType = CallTransportType.CELLULAR,
        lineId = row.lineId,
        lineLabel = row.lineLabel,
        remoteNumber = visibleNumber,
        remoteName = if (presentationHides) noIdentityLabel
            else row.cachedName.ifBlank { visibleNumber.ifBlank { noIdentityLabel } },
        nameSource = when {
            presentationHides -> CallerNameSource.UNKNOWN
            row.cachedName.isNotBlank() -> CallerNameSource.SYSTEM_CACHED
            visibleNumber.isNotBlank() -> CallerNameSource.NUMBER
            else -> CallerNameSource.UNKNOWN
        },
        direction = directionFor(row.providerType),
        outcome = outcomeFor(row.providerType),
        timestampMs = row.timestampMs,
        durationSec = row.durationSec
        )
    }

    /**
     * Decodes a persisted SIP row. Direction and name source are serialized
     * (name_source since schema v3), so an unreadable or legacy direction
     * falls back to [CallDirection.UNKNOWN] exactly as before, a pre-v3 or
     * unreadable name source stays [CallerNameSource.UNKNOWN] (already
     * decoded by the reader). Outcome is never serialized; since #846 it is
     * derived at decode from the stored duration only (positive duration
     * proves the call connected -> ANSWERED; zero stays UNKNOWN, never an
     * invented missed/declined). Since DB v5 the stored cause
     * JSON (when present) decodes into [UnifiedCallRecord.failureFields] /
     * [UnifiedCallRecord.failureVerbatim]; a legacy NULL cause decodes with
     * no failure fields, exactly as before.
     */
    fun mapSipRow(row: SipCallLogRow, lineLabel: String): UnifiedCallRecord {
        val snapshot = CallFailureJoin.decodeFailureSnapshot(row.cause)
        return UnifiedCallRecord(
            uniqueKey = "sip_${row.id}",
            localDbId = row.id,
            transportType = CallTransportType.SIP,
            lineId = if (row.accountId.isNotBlank()) CallLineId.Sip(row.accountId) else null,
            lineLabel = lineLabel,
            remoteNumber = row.remoteNumber,
            remoteName = row.remoteName.ifBlank { row.remoteNumber },
            nameSource = row.nameSource,
            direction = runCatching { CallDirection.valueOf(row.storedDirection) }
                .getOrDefault(CallDirection.UNKNOWN),
            timestampMs = row.timestampMs,
            durationSec = row.durationSec,
            // #833 cause carry only: decode the failure snapshot when present;
            // legacy NULL cause keeps today's decode exactly (outcome default
            // UNKNOWN, no failure fields). directionFor/outcomeFor platform
            // mapping is untouched.
            failureFields = snapshot?.fields,
            failureVerbatim = snapshot?.failureVerbatim,
            // #846: outcome is never serialized for SIP rows, but a stored
            // talk duration is a fact only a connected (answered) call
            // produces -- derive ANSWERED from it at decode. Zero duration
            // stays UNKNOWN: missed/declined/no-answer are never invented
            // from stored fields that cannot distinguish them. FAILED/MISSED/
            // REJECTED/BLOCKED rows keep their own disposition: a failed call
            // that connected (signalling lost mid-call) is never re-labelled
            // Answered from its duration.
            outcome = when {
                row.durationSec <= 0 -> CallOutcome.UNKNOWN
                row.storedDirection == "FAILED" || row.storedDirection == "MISSED" ||
                    row.storedDirection == "REJECTED" || row.storedDirection == "BLOCKED" -> CallOutcome.UNKNOWN
                else -> CallOutcome.ANSWERED
            },
            // #846: call type straight from the stored flag; null stays
            // unknown (older rows / system rows) and the card hides the row.
            videoCall = row.isVideo
        )
    }
}
