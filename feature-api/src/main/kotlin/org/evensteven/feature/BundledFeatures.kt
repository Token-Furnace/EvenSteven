package org.evensteven.feature

/**
 * Optional features whose presence is decided by the build variant
 * (issue #24), as opposed to runtime install state, which the #13
 * FeatureManager owns. This reports only the build-time half: bundled in
 * this APK or omitted from it.
 *
 * Pure mapping from the `:app` BuildConfig capability flags to the
 * feature set. No Android imports (see scripts/test_feature_contracts.py);
 * the platform layer passes the flag values in.
 */
enum class OptionalFeature {
    /** AMR-WB/AMR-NB audio codecs (vendored `libmsamr.so` plugin). */
    AMR_CODEC,

    /** SMS role-proof modules, linked in every build. */
    SMS_ROLE_PROOF,

    /**
     * Embedded Tailscale bridge (vendored Go AAR, #23). Reporting entry
     * only in this slice: the AAR still ships in every current build
     * (default bundled); Play on-demand delivery comes in follow-ups.
     */
    TAILSCALE,
}

/**
 * Build-time capability report for Play-independent variants.
 *
 * Truth table:
 * - `fdroidWithoutAmr=false` (standard/direct build): AMR bundled.
 * - `fdroidWithoutAmr=true` (`-PfdroidWithoutAmr=true`, CI smoke and the
 *   F-Droid recipe): AMR omitted.
 * - SMS proof modules are linked in every build, so SMS_ROLE_PROOF is always
 *   bundled (no flavour switch remains).
 * - `embeddedTailscaleBundled=true` (default, every current build):
 *   embedded Tailscale bundled; `false` (`-PwithoutEmbeddedTailscale=true`)
 *   reports it omitted — the AAR-exclusion build wiring is a #23 follow-up.
 */
object BundledFeatures {
    fun bundledFeatures(
        fdroidWithoutAmr: Boolean,
        embeddedTailscaleBundled: Boolean = true,
    ): Set<OptionalFeature> =
        buildSet {
            if (!fdroidWithoutAmr) add(OptionalFeature.AMR_CODEC)
            add(OptionalFeature.SMS_ROLE_PROOF)
            if (embeddedTailscaleBundled) add(OptionalFeature.TAILSCALE)
        }

    fun omittedFeatures(
        fdroidWithoutAmr: Boolean,
        embeddedTailscaleBundled: Boolean = true,
    ): Set<OptionalFeature> =
        OptionalFeature.entries.toSet() -
            bundledFeatures(fdroidWithoutAmr, embeddedTailscaleBundled)

    fun isBundled(
        feature: OptionalFeature,
        fdroidWithoutAmr: Boolean,
        embeddedTailscaleBundled: Boolean = true,
    ): Boolean = feature in bundledFeatures(
        fdroidWithoutAmr,
        embeddedTailscaleBundled,
    )
}
