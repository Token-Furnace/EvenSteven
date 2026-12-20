package org.evensteven.phone.ui

import androidx.annotation.StringRes
import org.evensteven.phone.R
import org.evensteven.phone.data.SystemCallLogMapper
import org.evensteven.phone.model.CallerNameSource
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
 * TalkBack description for a Recents row: title and visible subtitle, with
 * the source word guaranteed present when a source label is shown. The
 * visible subtitle already contains the source word when built by
 * [buildRecentSubtitle], so it is not repeated.
 */
fun recentRowContentDescription(
    title: String,
    subtitle: String,
    sourceLabelWord: String?
): String {
    val parts = mutableListOf<String>()
    if (title.isNotBlank()) parts += title
    if (subtitle.isNotBlank()) parts += subtitle
    if (!sourceLabelWord.isNullOrBlank() && !subtitle.contains(sourceLabelWord)) {
        parts += sourceLabelWord
    }
    return parts.joinToString(", ")
}
