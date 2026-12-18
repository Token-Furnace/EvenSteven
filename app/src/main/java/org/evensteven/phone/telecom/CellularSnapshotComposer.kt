package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentationDecision
import org.evensteven.phone.model.resolveCallerName

/** Pure snapshot composition result for one cellular call leg. */
internal data class CellularSnapshotComposition(
    val displayName: String,
    val nameSource: CallerNameSource,
    val remoteNumber: String,
    /** `presentation.showName`, carried through so the in-call UI never re-derives it. */
    val showName: Boolean,
)

/**
 * Single composition point for cellular snapshot name/number resolution.
 * Pure (no Android types); presentations are the core-model decision.
 */
internal object CellularSnapshotComposer {
    fun compose(
        presentation: CallerPresentationDecision,
        gatedNumber: String,
        contactName: String?,
        callerDisplayName: String,
        conferenceLabel: String?,
        simBadgeFallback: String,
        historyUnknownFallback: String,
    ): CellularSnapshotComposition {
        val (resolvedNameRaw, resolvedSource) = resolveCallerName(
            conference = conferenceLabel,
            contact = contactName,
            network = callerDisplayName,
            number = gatedNumber,
            fallback = simBadgeFallback,
        )
        val bothGated = conferenceLabel == null && !presentation.showNumber && !presentation.showName
        val resolvedName = if (bothGated) historyUnknownFallback else resolvedNameRaw
        val nameSource = if (bothGated) CallerNameSource.UNKNOWN else resolvedSource
        return CellularSnapshotComposition(
            displayName = resolvedName,
            nameSource = nameSource,
            remoteNumber = gatedNumber,
            showName = presentation.showName,
        )
    }
}
