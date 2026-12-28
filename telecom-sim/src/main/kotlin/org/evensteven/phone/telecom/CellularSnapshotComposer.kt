package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentationDecision
import org.evensteven.phone.model.resolveCallerName

/** Pure snapshot composition result for one cellular call leg. */
data class CellularSnapshotComposition(
    val displayName: String,
    val nameSource: CallerNameSource,
    val remoteNumber: String,
    val contactPhotoUri: String? = null,
    /** The carrier's caller ID as received (gated), even when another name is shown (#1489). */
    val sentName: String = "",
)

/**
 * Single composition point for cellular snapshot name/number resolution.
 * Pure (no Android types); presentations are the core-model decision.
 *
 * Presentation gating is enforced internally (issue #29/#30 residual): a
 * populated number/contact/network/photo passed in for a field the decision
 * disallows is dropped here, even if a caller forgot to pre-gate it. The
 * photo follows the name and the lookup: it survives only when both
 * `showName` and `allowLookup` hold. When no conference label and no shown
 * number/contact/network value remains, the display collapses to
 * [historyUnknownFallback] instead of the resolver's SIM-badge fallback.
 */
object CellularSnapshotComposer {
    fun compose(
        presentation: CallerPresentationDecision,
        gatedNumber: String,
        contactName: String?,
        callerDisplayName: String,
        conferenceLabel: String?,
        simBadgeFallback: String,
        historyUnknownFallback: String,
        contactPhotoUri: String? = null,
        builtInName: String? = null,
    ): CellularSnapshotComposition {
        val shownNumber = if (presentation.showNumber) gatedNumber else ""
        val shownContact = if (presentation.showName) contactName else null
        val shownBuiltIn = if (presentation.showName) builtInName else null
        val shownNetwork = if (presentation.showName) callerDisplayName else ""
        val shownPhoto = if (presentation.showName && presentation.allowLookup) {
            contactPhotoUri
        } else {
            null
        }
        val noIdentity = conferenceLabel == null &&
            shownNumber.isBlank() &&
            shownContact.isNullOrBlank() &&
            shownBuiltIn.isNullOrBlank() &&
            shownNetwork.isBlank()
        val (resolvedNameRaw, resolvedSource) = resolveCallerName(
            conference = conferenceLabel,
            contact = shownContact,
            builtIn = shownBuiltIn,
            network = shownNetwork,
            number = shownNumber,
            fallback = simBadgeFallback,
        )
        val resolvedName = if (noIdentity) historyUnknownFallback else resolvedNameRaw
        val nameSource = if (noIdentity) CallerNameSource.UNKNOWN else resolvedSource
        return CellularSnapshotComposition(
            displayName = resolvedName,
            nameSource = nameSource,
            remoteNumber = shownNumber,
            contactPhotoUri = shownPhoto,
            sentName = if (conferenceLabel == null) shownNetwork else "",
        )
    }

    /**
     * True when the built-in lookup should run for [presentation] when the
     * cached contact name is [cachedName]. Mirrors the contact-lookup gate
     * (issue #29/#30): both [CallerPresentationDecision.showName] and
     * [allowLookup] must hold, and no non-blank cached name may exist.
     * The manager calls this before starting a lookup; [compose] remains the
     * second layer and still drops a built-in name when showName is false.
     */
    fun shouldRunBuiltInLookup(
        presentation: CallerPresentationDecision,
        cachedName: String?,
    ): Boolean = presentation.showName && presentation.allowLookup && cachedName.isNullOrBlank()
}
