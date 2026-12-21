package org.evensteven.phone.ui

import androidx.annotation.StringRes
import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.UnifiedCallRecord

/**
 * Pure Recents row presentation helpers (issue #37 step 1).
 *
 * Maps a history record's [CallerNameSource] to a short visible source label
 * and builds the subtitle / TalkBack description for a Recents row. No
 * Compose or Android view types: localized words are passed in by the
 * caller, so the matrix below is unit-testable on the JVM.
 *
 * Only CONTACT and SYSTEM_CACHED get a label. SYSTEM_CACHED is wording for
 * a system-cached name whose provenance Android does not expose -- never a
 * claim that the name came from the network or from a contact. NUMBER needs
 * no badge (the digits are the title) and UNKNOWN must not invent a claim,
 * so both -- and every other source -- are unlabeled.
 */
enum class RecentNameSourceLabel(@StringRes val labelRes: Int) {
    CONTACT(R.string.history_name_source_contact),
    SYSTEM_CACHED(R.string.history_name_source_cached)
}

fun recentNameSourceLabel(source: CallerNameSource): RecentNameSourceLabel? = when (source) {
    CallerNameSource.CONTACT -> RecentNameSourceLabel.CONTACT
    CallerNameSource.SYSTEM_CACHED -> RecentNameSourceLabel.SYSTEM_CACHED
    else -> null
}

fun recentNameSourceLabel(record: UnifiedCallRecord): RecentNameSourceLabel? =
    recentNameSourceLabel(record.nameSource)

/**
 * Whether the user may add/edit a personal label on this row (issue #37):
 * only for an eligible visible number. The gate is
 * [SystemCallLogMapper.isEligibleLabelNumber] -- the same predicate
 * [org.evensteven.phone.data.applyPersonalLabel]
 * joins on -- so withheld rows (blanked by the mapper's presentation-aware
 * projection, or carrying a "-1"/"-2" sentinel from any producer) never
 * get the affordance and never display a label.
 */
fun personalLabelEligible(record: UnifiedCallRecord): Boolean =
    SystemCallLogMapper.isEligibleLabelNumber(record.remoteNumber)

/**
 * The personal-label annotation to show for a row, or null. The label is
 * annotation only: it is returned for the subtitle segment and is never
 * merged into the title/remoteName or the name source. Blank labels and
 * blank-number rows yield null.
 */
fun recentPersonalLabel(record: UnifiedCallRecord): String? {
    if (!personalLabelEligible(record)) return null
    return record.personalLabel?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Number to append to the subtitle when a name is shown without its number
 * (option 2 complement). Returns null when a source label is shown -- the
 * source label wins subtitle space -- or when the name is blank, the number
 * is blank, or the name already is the number.
 */
fun recentNumberToAppend(record: UnifiedCallRecord): String? {
    if (recentNameSourceLabel(record.nameSource) != null) return null
    return if (
        record.remoteName.isNotBlank() &&
        record.remoteNumber.isNotBlank() &&
        record.remoteName != record.remoteNumber
    ) {
        record.remoteNumber
    } else {
        null
    }
}

/**
 * Subtitle text: `line • personal label • source • number • time • duration`.
 * The personal label (when present) is the second segment and the source
 * label the third, so ellipsis truncation drops the tail (time/duration)
 * before both annotations. [numberAppend] is dropped whenever
 * [sourceLabelWord] is shown (source wins over the appended number; see
 * [recentNumberToAppend]); a personal label alone does not suppress it.
 */
fun buildRecentSubtitle(
    lineLabel: String,
    timeText: String,
    durationSec: Long,
    sourceLabelWord: String?,
    numberAppend: String?,
    personalLabelWord: String? = null,
    separator: String = " • ",
    durationText: String? = if (durationSec > 0) "${durationSec}s" else null
): String {
    val numberSegment = if (sourceLabelWord.isNullOrBlank()) numberAppend else null
    return listOf(lineLabel, personalLabelWord, sourceLabelWord, numberSegment, timeText, durationText)
        .filter { !it.isNullOrBlank() }
        .joinToString(separator)
}

/**
 * TalkBack description for a Recents row: name/number, direction, result and
 * time (#846). Blank segments are dropped; the count suffix rides on the
 * time word exactly as displayed.
 */
fun recentRowContentDescription(
    title: String,
    directionWord: String?,
    resultWord: String?,
    timeWord: String?
): String {
    val parts = mutableListOf<String>()
    if (title.isNotBlank()) parts += title
    val direction = directionWord?.trim()
    if (!direction.isNullOrBlank()) parts += direction
    // Declined rows have direction == result ("Declined"): say it once.
    val result = resultWord?.trim()
    if (!result.isNullOrBlank() && !result.equals(direction, ignoreCase = true)) parts += result
    if (!timeWord.isNullOrBlank()) parts += timeWord
    return parts.joinToString(", ")
}

/**
 * Relative/short time bucket for a Recents row (#846): rows scan at a glance,
 * so recent calls show a short relative stamp and older ones fall back to a
 * short absolute date rendered by the caller.
 */
enum class RecentsTimeBucket {
    JUST_NOW, MINUTES, HOURS, DAYS, WEEKS, OLDER
}

fun recentsTimeBucket(timestampMs: Long, nowMs: Long): RecentsTimeBucket {
    val diff = (nowMs - timestampMs).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> RecentsTimeBucket.JUST_NOW
        diff < 3_600_000L -> RecentsTimeBucket.MINUTES
        diff < 86_400_000L -> RecentsTimeBucket.HOURS
        diff < 7L * 86_400_000L -> RecentsTimeBucket.DAYS
        diff < 28L * 86_400_000L -> RecentsTimeBucket.WEEKS
        else -> RecentsTimeBucket.OLDER
    }
}

/** Whole units for the bucket, floored at 1; OLDER carries no value. */
fun recentsTimeValue(timestampMs: Long, nowMs: Long): Int {
    val diff = (nowMs - timestampMs).coerceAtLeast(0L)
    val minutes = (diff / 60_000L).coerceAtLeast(1L).toInt()
    return when (recentsTimeBucket(timestampMs, nowMs)) {
        RecentsTimeBucket.JUST_NOW, RecentsTimeBucket.OLDER -> 0
        RecentsTimeBucket.MINUTES -> minutes
        RecentsTimeBucket.HOURS -> (diff / 3_600_000L).coerceAtLeast(1L).toInt()
        RecentsTimeBucket.DAYS -> (diff / 86_400_000L).coerceAtLeast(1L).toInt()
        RecentsTimeBucket.WEEKS -> (diff / (7L * 86_400_000L)).coerceAtLeast(1L).toInt()
    }
}

/**
 * Count suffix for the row time, "(N)" when several calls share the row
 * (#846). null or a single call carries no suffix; the suffix appears only
 * when the caller supplies it.
 */
fun recentTimeCountSuffix(count: Int?): String =
    if (count != null && count > 1) " ($count)" else ""

/** Whether the row shows its line/account indicator: only with >1 line (#846). */
fun recentsShowLineIndicator(sims: Int, enabledSips: Int): Boolean =
    sims + enabledSips > 1

/** TalkBack direction word per row kind (#846); every kind stays distinct. */
fun recentsDirectionWordRes(direction: CallDirection): Int = when (direction) {
    CallDirection.INCOMING -> R.string.phase_incoming
    CallDirection.OUTGOING -> R.string.history_outgoing
    CallDirection.MISSED -> R.string.history_missed
    CallDirection.REJECTED -> R.string.history_declined
    CallDirection.BLOCKED -> R.string.history_blocked
    CallDirection.ANSWERED_ELSEWHERE -> R.string.history_elsewhere
    CallDirection.VOICEMAIL -> R.string.history_voicemail
    CallDirection.UNKNOWN -> R.string.history_unknown
}

/**
 * Result word for the card/row (#846): answered/missed/declined/blocked, null
 * only when the outcome is unknown. Failed rows wait for the #833 mapping
 * (step 2) and are omitted entirely, never invented.
 */
fun recentsResultWordRes(outcome: CallOutcome): Int? = when (outcome) {
    CallOutcome.ANSWERED -> R.string.recents_result_answered
    CallOutcome.MISSED -> R.string.recents_result_missed
    CallOutcome.REJECTED -> R.string.history_declined
    CallOutcome.BLOCKED -> R.string.history_blocked
    CallOutcome.UNKNOWN -> null
}
