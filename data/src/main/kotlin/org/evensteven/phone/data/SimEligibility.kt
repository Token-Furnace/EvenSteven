package org.evensteven.phone.data

/**
 * Pure eligibility evidence for one cellular PhoneAccountHandle candidate.
 * No Android types: the SimDiscovery adapter populates every field from
 * public APIs; when PhoneAccount metadata is absent/unreadable the adapter
 * sets [metadataPresent] false (other fields are then placeholders).
 */
data class SimDescriptor(
    val subscriptionId: Int?,
    val capabilities: Int,
    val selfManaged: Boolean,
    val enabled: Boolean,
    val supportsTel: Boolean,
    val ownPackage: Boolean,
    val metadataPresent: Boolean = true,
)

enum class SimEligibilityDecision {
    ELIGIBLE,
    REJECT_OWN_PACKAGE,
    REJECT_NO_SUBSCRIPTION,
    REJECT_SELF_MANAGED,
    REJECT_DISABLED,
    REJECT_NON_TEL,
    REJECT_SENTINEL,
    REJECT_METADATA_UNAVAILABLE,
}

// Mirrors of android.telecom.PhoneAccount capability bits. Symbolic constants
// are referenced only in the adapter; values verified against the SDK stub.
private const val CAPABILITY_SELF_MANAGED = 2048

/**
 * Ordinary picker/placement eligibility only; emergency paths never call this.
 *
 * The subscription mapping is authoritative positive evidence, so
 * SIM_SUBSCRIPTION is NOT required; capabilities are used only negatively
 * (self-managed). Metadata-absent handles are rejected outright
 * ([SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE], checked first): the
 * mapping proves a voice subscription, not that the account is enabled,
 * tel-capable, or not self-managed, so without metadata none of those
 * exclusions can be shown to pass. The adapter re-reads on every
 * resume/dial refresh, so a transient metadata failure self-heals instead of
 * leaving an unverifiable line selectable.
 *
 * The former legacy (API<30) predicate is gone: the app floor is 33 (#851),
 * where getSubscriptionId(handle) always exists.
 */
fun eligibilityOf(d: SimDescriptor): SimEligibilityDecision {
    if (!d.metadataPresent) return SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE
    val selfManaged = d.selfManaged || (d.capabilities and CAPABILITY_SELF_MANAGED) != 0
    if (d.ownPackage) return SimEligibilityDecision.REJECT_OWN_PACKAGE
    // Int.MAX_VALUE is the placeholder sentinel filtered in matchSubscriptions;
    // null/-1 are the platform's no-subscription answers (INVALID id is -1).
    if (d.subscriptionId == Int.MAX_VALUE) return SimEligibilityDecision.REJECT_SENTINEL
    if (d.subscriptionId == null || d.subscriptionId < 0) {
        return SimEligibilityDecision.REJECT_NO_SUBSCRIPTION
    }
    if (selfManaged) return SimEligibilityDecision.REJECT_SELF_MANAGED
    if (!d.enabled) return SimEligibilityDecision.REJECT_DISABLED
    if (!d.supportsTel) return SimEligibilityDecision.REJECT_NON_TEL
    return SimEligibilityDecision.ELIGIBLE
}
