package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SimEligibilityTest {
    // Mirrors of android.telecom.PhoneAccount bits, as in SimEligibility.kt.
    private val callProvider = 2
    private val simSubscription = 4
    private val selfManagedCapability = 2048

    private fun descriptor(
        subscriptionId: Int? = 42,
        capabilities: Int = simSubscription or callProvider,
        selfManaged: Boolean = false,
        enabled: Boolean = true,
        supportsTel: Boolean = true,
        ownPackage: Boolean = false,
        metadataPresent: Boolean = true,
    ) = SimDescriptor(
        subscriptionId, capabilities, selfManaged, enabled, supportsTel, ownPackage, metadataPresent
    )

    private fun modern(d: SimDescriptor) = eligibilityOf(d, legacyApi = false)

    private fun legacy(d: SimDescriptor) = eligibilityOf(d, legacyApi = true)

    // --- Modern (API>=30): subscription mapping is authoritative ---

    @Test fun validSimIsEligibleModern() {
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(descriptor()))
    }

    @Test fun modernDoesNotRequireSimSubscriptionCapability() {
        // Mapped subscription with no capability bits at all still accepts.
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(descriptor(capabilities = 0)))
        assertEquals(
            SimEligibilityDecision.ELIGIBLE,
            modern(descriptor(capabilities = callProvider))
        )
    }

    @Test fun unmappedCallProviderIsRejectedModern() {
        // Generic managed calling account: CALL_PROVIDER only, no subscription (-1).
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            modern(descriptor(subscriptionId = -1, capabilities = callProvider))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            modern(descriptor(subscriptionId = null, capabilities = simSubscription))
        )
    }

    @Test fun sentinelSubscriptionIsRejectedModern() {
        assertEquals(
            SimEligibilityDecision.REJECT_SENTINEL,
            modern(descriptor(subscriptionId = Int.MAX_VALUE))
        )
    }

    @Test fun selfManagedMappedSimIsRejectedModern() {
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            modern(
                descriptor(
                    capabilities = simSubscription or selfManagedCapability,
                    selfManaged = true
                )
            )
        )
        // Capability bit alone (negative use) also rejects.
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            modern(descriptor(capabilities = simSubscription or selfManagedCapability))
        )
    }

    @Test fun disabledSimIsRejectedModern() {
        assertEquals(SimEligibilityDecision.REJECT_DISABLED, modern(descriptor(enabled = false)))
    }

    @Test fun sipSchemeOnlyAccountIsRejectedModern() {
        assertEquals(
            SimEligibilityDecision.REJECT_NON_TEL,
            modern(descriptor(supportsTel = false))
        )
    }

    @Test fun ownPackageIsRejectedModern() {
        assertEquals(
            SimEligibilityDecision.REJECT_OWN_PACKAGE,
            modern(descriptor(ownPackage = true))
        )
    }

    @Test fun metadataAbsentIsRejectedModernEvenWhenMapped() {
        // #27 residual: a uniquely mapped voice subscription with unreadable
        // PhoneAccount metadata is dropped fail-closed, even if every other
        // (placeholder) field looks eligible; metadata absence wins first.
        assertEquals(
            SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE,
            modern(descriptor(metadataPresent = false))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE,
            modern(
                descriptor(
                    subscriptionId = 17,
                    capabilities = 0,
                    enabled = false,
                    supportsTel = false,
                    ownPackage = true,
                    metadataPresent = false
                )
            )
        )
    }

    @Test fun metadataAbsentIsRejectedLegacyToo() {
        assertEquals(
            SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE,
            legacy(descriptor(subscriptionId = null, metadataPresent = false))
        )
    }

    @Test fun twoActiveSimsAreBothEligibleModern() {
        // Eligibility keys on subscription evidence; the descriptor has no slot.
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(descriptor(subscriptionId = 42)))
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(descriptor(subscriptionId = 17)))
    }

    @Test fun modernRejectionPrecedence() {
        assertEquals(
            SimEligibilityDecision.REJECT_OWN_PACKAGE,
            modern(descriptor(selfManaged = true, enabled = false, supportsTel = false, ownPackage = true))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            modern(descriptor(selfManaged = true, enabled = false, supportsTel = false))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_DISABLED,
            modern(descriptor(enabled = false, supportsTel = false))
        )
    }

    // --- Legacy (API 26-29): former readSimAccount predicate, exactly ---

    @Test fun validSimIsEligibleLegacy() {
        // No subscription lookup exists pre-30; the adapter passes null.
        assertEquals(
            SimEligibilityDecision.ELIGIBLE,
            legacy(descriptor(subscriptionId = null))
        )
    }

    @Test fun legacyRejectsCallProviderOnly() {
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            legacy(descriptor(subscriptionId = null, capabilities = callProvider))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            legacy(descriptor(subscriptionId = -1, capabilities = callProvider))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            legacy(descriptor(subscriptionId = null, capabilities = 0))
        )
    }

    @Test fun legacyRejectsSelfManaged() {
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            legacy(
                descriptor(
                    subscriptionId = null,
                    capabilities = simSubscription or selfManagedCapability,
                    selfManaged = true
                )
            )
        )
    }

    @Test fun legacyRejectsDisabledAndNonTel() {
        assertEquals(
            SimEligibilityDecision.REJECT_DISABLED,
            legacy(descriptor(subscriptionId = null, enabled = false))
        )
        assertEquals(
            SimEligibilityDecision.REJECT_NON_TEL,
            legacy(descriptor(subscriptionId = null, supportsTel = false))
        )
    }

    @Test fun legacyRejectsOwnPackage() {
        assertEquals(
            SimEligibilityDecision.REJECT_OWN_PACKAGE,
            legacy(descriptor(subscriptionId = null, ownPackage = true))
        )
    }

    @Test fun legacyChecksSimCapabilityBeforeSelfManaged() {
        // Former predicate order: SIM_SUBSCRIPTION, then SELF_MANAGED, enabled, tel.
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            legacy(
                descriptor(
                    subscriptionId = null,
                    capabilities = selfManagedCapability,
                    selfManaged = true,
                    enabled = false
                )
            )
        )
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            legacy(
                descriptor(
                    subscriptionId = null,
                    capabilities = simSubscription or selfManagedCapability,
                    enabled = false,
                    supportsTel = false
                )
            )
        )
    }

    @Test fun legacyIgnoresSubscriptionIdLikeTheFormerPredicate() {
        // Faithful transcription: the pre-30 code never consulted a subscription
        // id, so a SIM-capability account accepts regardless of this field.
        // The adapter always passes null here in production.
        assertEquals(
            SimEligibilityDecision.ELIGIBLE,
            legacy(descriptor(subscriptionId = -1))
        )
    }
}
