package org.evensteven.phone.ui

import androidx.annotation.StringRes
import org.evensteven.phone.R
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
 * Subtitle text: `line • source • number • time • duration`. The source
 * label (when present) is the second segment so ellipsis truncation drops
 * the tail (time/duration) before provenance. [numberAppend] is dropped
 * whenever [sourceLabelWord] is shown (source wins; see
 * [recentNumberToAppend]).
 */
fun buildRecentSubtitle(
    lineLabel: String,
    timeText: String,
    durationSec: Long,
    sourceLabelWord: String?,
    numberAppend: String?
): String {
    val numberSegment = if (sourceLabelWord.isNullOrBlank()) numberAppend else null
    val durationText = if (durationSec > 0) "${durationSec}s" else null
    return listOf(lineLabel, sourceLabelWord, numberSegment, timeText, durationText)
        .filter { !it.isNullOrBlank() }
        .joinToString(" • ")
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
