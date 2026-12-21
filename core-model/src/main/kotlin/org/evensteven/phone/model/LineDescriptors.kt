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
    // Issue #750 Part B: per-account video permission (SipAccount.videoEnabled).
    val videoEnabled: Boolean = false
) {
    val id: CallLineId.Sip get() = CallLineId.Sip(accountId)

    val effectiveLabel: String
        get() = displayName.trim().ifBlank {
            domain.trim().ifBlank { username.trim().ifBlank { "SIP" } }
        }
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
