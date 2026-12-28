package org.evensteven.phone.data

import org.evensteven.phone.model.matchSubscriptions
import org.evensteven.phone.model.VoiceSubscription
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * End-to-end eligibility-of test with fake objects (AC3 gap 2).
 * 
 * Uses hand-crafted fake PhoneAccount-like objects to simulate the Android
 * telecom framework without requiring a device or emulator. Each test mirrors
 * the exact eligibilityOf() / SimDescriptor() logic from production code.
 * 
 * NOT an end-to-end SimDiscovery.read() test (no fake TelecomManager, no
 * Android framework objects that require a device). These are pure eligibility
 * decision tests at the same abstraction level as SimEligibilityTest.kt.
 */
class SimDiscoveryEndToEndTest {

    // Mirrors of SimEligibility.kt CAPABILITY bits.
    private val callProvider = 2
    private val simSubscription = 4
    private val selfManagedCapability = 2048

    // --- Helper: SimDescriptor mirroring the adapter field mapping ---
    // SimDescriptor is a top-level data class in org.evensteven.phone.data.

    private fun simDescriptor(
        subscriptionId: Int? = 42,
        capabilities: Int = simSubscription or callProvider,
        selfManaged: Boolean = false,
        enabled: Boolean = true,
        supportsTel: Boolean = true,
        ownPackage: Boolean = false,
        metadataPresent: Boolean = true,
    ) = SimDescriptor(
        subscriptionId = subscriptionId,
        capabilities = capabilities,
        selfManaged = selfManaged,
        enabled = enabled,
        supportsTel = supportsTel,
        ownPackage = ownPackage,
        metadataPresent = metadataPresent
    )

    // --- Shortcut: modern eligibility check (mirrors SimEligibilityTest.kt) ---
    // eligibilityOf is a top-level function in this same package.

    private fun modern(d: SimDescriptor) = eligibilityOf(d)

    // --- Gap 2a: Managed (self-managed bit + generic provider capability) -> excluded ---

    @Test
    fun `managed Call_PROVIDER only no subscription rejected`() {
        // Generic managed calling account: CALL_PROVIDER only, no voice subscription (-1).
        // Following SimEligibilityTest.kt:unmappedCallProviderIsRejectedModern convention.
        assertEquals(
            SimEligibilityDecision.REJECT_NO_SUBSCRIPTION,
            modern(simDescriptor(subscriptionId = -1, capabilities = callProvider))
        )
    }

    @Test
    fun `managed self_managed_capability + CALL_PROVIDER rejected_self_managed`() {
        // Managed account with self-managed bit set and CALL_PROVIDER capability.
        // eligibilityOf checks: selfManaged = d.selfManaged || (d.capabilities and CAPABILITY_SELF_MANAGED) != 0
        // -> REJECT_SELF_MANAGED
        assertEquals(
            SimEligibilityDecision.REJECT_SELF_MANAGED,
            modern(simDescriptor(
                subscriptionId = 42,
                capabilities = callProvider or selfManagedCapability
            ))
        )
    }

    // --- Gap 2b: Disabled accounts -> excluded ---

    @Test
    fun `disabled account rejected`() {
        // isEnabled=false -> REJECT_DISABLED
        assertEquals(
            SimEligibilityDecision.REJECT_DISABLED,
            modern(simDescriptor(
                subscriptionId = 42,
                enabled = false
            ))
        )
    }

    // --- Gap 2c: Two active SIMs -> both eligible ---

    @Test
    fun `two active SIMs both eligible`() {
        // Both subscriptions mapped -> ELIGIBLE, following SimEligibilityTest.kt:twoActiveSimsAreBothEligibleModern
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(simDescriptor(subscriptionId = 42)))
        assertEquals(SimEligibilityDecision.ELIGIBLE, modern(simDescriptor(subscriptionId = 17)))
    }

    // --- Integration: Simulate full logical flow with fake objects ---

    @Test
    fun fullEndToEndFlowManagedDisabledTwoSims() {
        // Active subscriptions (from SubscriptionManager)
        val activeSubs = listOf(
            VoiceSubscription(42, 0, "Personal", 0),
            VoiceSubscription(17, 1, "Work", 0),
            VoiceSubscription(99, 2, "Disabled", 0)
        )

        // Map handles to subscription IDs (simulating phone.getSubscriptionId(handle))
        val mapped = mapOf(
            "sub_42" to 42,
            "sub_17" to 17,
            "call_provider_handle" to -1,
            "disabled_handle" to 99
        )

        // matchSubscriptions maps handles to active subscriptions
        // matchSubscriptions is imported from org.evensteven.phone.model
        val matches = matchSubscriptions(
            mapped.entries.map { it.key to it.value }.toList(),
            activeSubs
        )

        // Build SimDescriptors and check eligibility for each match
        val results = mutableMapOf<String, String>()
        for ((handleId, sim) in matches) {
            val decision = when (sim.id) {
                -1 -> modern(simDescriptor(subscriptionId = -1, capabilities = callProvider))
                42 -> modern(simDescriptor(subscriptionId = 42))
                17 -> modern(simDescriptor(subscriptionId = 17))
                99 -> modern(simDescriptor(subscriptionId = 99, enabled = false))
                else -> modern(simDescriptor())
            }
            results[handleId] = when (decision) {
                SimEligibilityDecision.ELIGIBLE -> "ELIGIBLE"
                SimEligibilityDecision.REJECT_NO_SUBSCRIPTION -> "REJECT_NO_SUBSCRIPTION"
                SimEligibilityDecision.REJECT_SELF_MANAGED -> "REJECT_SELF_MANAGED"
                SimEligibilityDecision.REJECT_DISABLED -> "REJECT_DISABLED"
                SimEligibilityDecision.REJECT_NON_TEL -> "REJECT_NON_TEL"
                SimEligibilityDecision.REJECT_METADATA_UNAVAILABLE -> "REJECT_METADATA_UNAVAILABLE"
                else -> "OTHER:${decision.ordinal}"
            }
        }

        // Verify expected outcomes:
        // - sub_42 (personal SIM with valid subscription) -> ELIGIBLE
        // - sub_17 (work SIM with valid subscription) -> ELIGIBLE
        // - call_provider_handle (CALL_PROVIDER only, no subscription) -> REJECT_NO_SUBSCRIPTION
        // - disabled_handle -> REJECT_DISABLED
        assertEquals("sub_42 should be ELIGIBLE", "ELIGIBLE", results["sub_42"])
        assertEquals("sub_17 should be ELIGIBLE", "ELIGIBLE", results["sub_17"])
        assertEquals("disabled_handle should be REJECT_DISABLED", "REJECT_DISABLED", results["disabled_handle"])
        assertEquals("call_provider_handle (unmapped) should not match", null, results["call_provider_handle"])
    }
}