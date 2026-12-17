package org.evensteven.feature

/**
 * Optional features whose presence is decided by the build variant
 * (issue #24), as opposed to runtime install state (#13 FeatureManager,
 * not implemented). This reports only the build-time half: bundled in
 * this APK or omitted from it.
 *
 * Pure mapping from the `:app` BuildConfig capability flags to the
 * feature set. No Android imports (see scripts/test_feature_contracts.py);
 * the platform layer passes the flag values in.
 */
enum class OptionalFeature {
    /** AMR-WB/AMR-NB audio codecs (vendored `libmsamr.so` plugin). */
    AMR_CODEC,

    /** SMS role-proof modules, linked only in the smsRoleProof flavour. */
    SMS_ROLE_PROOF,
}

/**
 * Build-time capability report for Play-independent variants.
 *
 * Truth table:
 * - `fdroidWithoutAmr=false` (standard/direct build): AMR bundled.
 * - `fdroidWithoutAmr=true` (`-PfdroidWithoutAmr=true`, CI smoke and the
 *   F-Droid recipe): AMR omitted.
 * - `smsRoleProof=true`: SMS proof modules bundled; otherwise omitted
 *   (standard builds ship only the feature-api contracts).
 */
object BundledFeatures {
    fun bundledFeatures(fdroidWithoutAmr: Boolean, smsRoleProof: Boolean): Set<OptionalFeature> =
        buildSet {
            if (!fdroidWithoutAmr) add(OptionalFeature.AMR_CODEC)
            if (smsRoleProof) add(OptionalFeature.SMS_ROLE_PROOF)
        }

    fun omittedFeatures(fdroidWithoutAmr: Boolean, smsRoleProof: Boolean): Set<OptionalFeature> =
        OptionalFeature.entries.toSet() - bundledFeatures(fdroidWithoutAmr, smsRoleProof)

    fun isBundled(
        feature: OptionalFeature,
        fdroidWithoutAmr: Boolean,
        smsRoleProof: Boolean,
    ): Boolean = feature in bundledFeatures(fdroidWithoutAmr, smsRoleProof)
}
