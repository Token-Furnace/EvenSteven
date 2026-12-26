package org.evensteven.phone.telecom

/**
 * Pure decision for Telecom's SELECT_PHONE_ACCOUNT state (#895).
 *
 * Chooses what to do when a placed call requires a phone account to be selected
 * but Telecom has not selected one (e.g. two SIMs, no default). Operates only on
 * account-id strings so it stays unit-testable with no Android types.
 *
 * @param candidateIds call-capable cellular/SIM account ids, in deterministic
 *   order (caller filters; this function never invents ids).
 * @param preferredId the remembered/preferred account id, or null when none.
 * @param isEmergency true when the dialed number is an emergency number.
 */
fun choosePhoneAccount(
    candidateIds: List<String>,
    preferredId: String?,
    isEmergency: Boolean,
): SelectPhoneAccountDecision {
    if (candidateIds.isEmpty()) return SelectPhoneAccountDecision.FailCall
    if (isEmergency) {
        // Never prompt, never fail while a candidate exists.
        return SelectPhoneAccountDecision.AutoSelect(candidateIds.first())
    }
    if (candidateIds.size == 1) {
        return SelectPhoneAccountDecision.AutoSelect(candidateIds.single())
    }
    // Multiple candidates.
    if (preferredId != null && preferredId in candidateIds) {
        return SelectPhoneAccountDecision.AutoSelect(preferredId)
    }
    // Preferred missing or absent among multiple -> prompt the user.
    return SelectPhoneAccountDecision.PromptUser
}

sealed interface SelectPhoneAccountDecision {
    data class AutoSelect(val accountId: String) : SelectPhoneAccountDecision
    data object PromptUser : SelectPhoneAccountDecision
    data object FailCall : SelectPhoneAccountDecision
}
