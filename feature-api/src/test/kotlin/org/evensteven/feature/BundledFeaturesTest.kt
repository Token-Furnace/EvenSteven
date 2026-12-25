package org.evensteven.feature

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build-time capability truth table (issue #24 F2). SMS modules link in every build. */
class BundledFeaturesTest {

    @Test
    fun standard_build_bundles_every_feature() {
        // Default build: AMR present, SMS modules always linked, Tailscale bundled.
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroid = false),
        )
        assertEquals(
            emptySet<OptionalFeature>(),
            BundledFeatures.omittedFeatures(fdroid = false),
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.AMR_CODEC, fdroid = false))
        assertTrue(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroid = false))
        assertTrue(BundledFeatures.isBundled(OptionalFeature.TAILSCALE, fdroid = false))
    }

    @Test
    fun fdroid_without_amr_omits_amr_codec_only() {
        // -Pfdroid=true (CI smoke and the F-Droid recipe): AMR omitted,
        // the always-linked SMS modules stay bundled.
        assertEquals(
            setOf(OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroid = true),
        )
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC),
            BundledFeatures.omittedFeatures(fdroid = true),
        )
        assertFalse(BundledFeatures.isBundled(OptionalFeature.AMR_CODEC, fdroid = true))
        assertTrue(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroid = true))
    }

    @Test
    fun sms_role_proof_is_bundled_without_any_switch() {
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroid = false),
        )
        assertEquals(
            emptySet<OptionalFeature>(),
            BundledFeatures.omittedFeatures(fdroid = false),
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroid = false))
    }

    @Test
    fun without_embedded_tailscale_omits_tailscale() {
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC, OptionalFeature.SMS_ROLE_PROOF),
            BundledFeatures.bundledFeatures(
                fdroid = false,
                embeddedTailscaleBundled = false,
            ),
        )
        assertEquals(
            setOf(OptionalFeature.TAILSCALE),
            BundledFeatures.omittedFeatures(
                fdroid = false,
                embeddedTailscaleBundled = false,
            ),
        )
        assertFalse(
            BundledFeatures.isBundled(
                OptionalFeature.TAILSCALE,
                fdroid = false,
                embeddedTailscaleBundled = false,
            )
        )
        assertTrue(BundledFeatures.isBundled(OptionalFeature.SMS_ROLE_PROOF, fdroid = false))
        assertTrue(BundledFeatures.isBundled(OptionalFeature.TAILSCALE, fdroid = false))
    }

    @Test
    fun fdroid_without_amr_keeps_sms_and_tailscale() {
        assertEquals(
            setOf(OptionalFeature.SMS_ROLE_PROOF, OptionalFeature.TAILSCALE),
            BundledFeatures.bundledFeatures(fdroid = true),
        )
        assertEquals(
            setOf(OptionalFeature.AMR_CODEC),
            BundledFeatures.omittedFeatures(fdroid = true),
        )
    }
}
