package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build-time capability truth table (issue #24 F2). */
class BundledFeaturesTest {

    @Test
    fun standard_build_bundles_amr_only() {
        // Default: no -PfdroidWithoutAmr, no -PsmsRoleProof.
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroidWithoutAmr = false, smsRoleProof = false),
        )
        assertEquals(
            setOf(OptionalFeature.SMS_ROLE_PROOF),
            BundledFeatures.omittedFeatures(fdroidWithoutAmr = false, smsRoleProof = false),
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.AMR_CODEC, fdroidWithoutAmr = false, smsRoleProof = false))
        assertFalse(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroidWithoutAmr = false, smsRoleProof = false))
    }

    @Test
    fun fdroid_without_amr_omits_amr_codec() {
        // -PfdroidWithoutAmr=true (CI smoke and the F-Droid recipe).
        assertEquals(
            setOf(OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroidWithoutAmr = true, smsRoleProof = false),
        )
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.SMS_ROLE_PROOF),
            BundledFeatures.omittedFeatures(fdroidWithoutAmr = true, smsRoleProof = false),
        )
        assertFalse(BundledFeatures.isBundled(OptionalFeature.AMR_CODEC, fdroidWithoutAmr = true, smsRoleProof = false))
    }

    @Test
    fun sms_role_proof_bundles_sms_modules() {
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroidWithoutAmr = false, smsRoleProof = true),
        )
        assertEquals(
            emptySet<OptionalFeature>(),
            BundledFeatures.omittedFeatures(fdroidWithoutAmr = false, smsRoleProof = true),
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroidWithoutAmr = false, smsRoleProof = true))
    }

    @Test
    fun without_embedded_tailscale_omits_tailscale() {
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC),
            BundledFeatures.bundledFeatures(
                fdroidWithoutAmr = false,
                smsRoleProof = false,
                embeddedTailscaleBundled = false,
            ),
        )
        assertEquals(
            setOf(OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.omittedFeatures(
                fdroidWithoutAmr = false,
                smsRoleProof = false,
                embeddedTailscaleBundled = false,
            ),
        )
        assertFalse(
            BundledFeatures.isBundled(
                OptionalFeature.TAILSCALE,
                fdroidWithoutAmr = false,
                smsRoleProof = false,
                embeddedTailscaleBundled = false,
            )
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.TAILSCALE, fdroidWithoutAmr = false, smsRoleProof = false))
    }

    @Test
    fun fdroid_without_amr_omits_amr_even_in_sms_role_proof() {
        assertEquals(
            setOf(OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroidWithoutAmr = true, smsRoleProof = true),
        )
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC),
            BundledFeatures.omittedFeatures(fdroidWithoutAmr = true, smsRoleProof = true),
        )
    }
}
