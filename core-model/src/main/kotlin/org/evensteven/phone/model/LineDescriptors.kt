package org.evensteven.phone.model

/**
 * Pure JVM-safe descriptor of a SIP line (used by strict CallRouter and UI).
 * Moved from app CallLine.kt for :core-routing (no Compose runtime here, so
 * no @Immutable; equality/hash semantics unchanged).
 */
data class SipLineDescriptor(
    val accountId: String,
    val displayName: String,
    val username: String,
    val domain: String,
    val enabled: Boolean,
    val registrationState: RegistrationState,
    val registrationDetail: String = "",
    // Issue #1262: per-account video permission carried on the line so the UI can
    // stop offering video on lines that cannot do video (false = hide video).
    val videoEnabled: Boolean = true,
    // Issue #1462: the account's voicemail number, carried on the line so the
    // dialpad voicemail decision stays pure and line-scoped. Empty = none set.
    val voicemailNumber: String = ""
) {
    val id: CallLineId.Sip get() = CallLineId.Sip(accountId)

    val effectiveLabel: String
        get() = displayName.trim().ifBlank {
            domain.trim().ifBlank { username.trim().ifBlank { "SIP" } }
        }

    /**
     * Issue #1262: whether this line may be offered video at all: the account's
     * video permission is on (a media-rejected outgoing video invite persists
     * videoEnabled=false on the account until the line's settings switch turns
     * it back on or local video connects again), and the provider domain is not
     * audio-only.
     */
    fun canOfferVideo(): Boolean =
        videoEnabled && !AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)
}

data class AvailableLinesSnapshot(
    val sims: List<SimLineDescriptor>,
    val sips: List<SipLineDescriptor>
) {
    val enabledSips: List<SipLineDescriptor>
        get() = sips.filter { it.enabled }

    // Unique-only: duplicate exact ids are ambiguous, never first-matched.
    fun findSim(id: CallLineId.Sim): SimLineDescriptor? =
        sims.singleOrNull { it.id == id }

    fun findSip(id: CallLineId.Sip): SipLineDescriptor? =
        sips.firstOrNull { it.accountId == id.accountId }

    fun labelFor(id: CallLineId?): String? = when (id) {
        is CallLineId.Sim -> findSim(id)?.effectiveLabel
        // Display-only: a legacy pin labels via the same unique-only rule;
        // the stored legacy key itself is not rewritten here.
        is CallLineId.LegacySim -> resolveLegacy(id, sims.map { it.id })?.let { findSim(it)?.effectiveLabel }
        is CallLineId.Sip -> findSip(id)?.effectiveLabel
        null -> null
    }
}
