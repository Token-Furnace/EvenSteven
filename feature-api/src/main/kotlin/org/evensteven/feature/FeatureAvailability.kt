package org.evensteven.feature

/**
 * Why an availability probe answered the way it did.
 *
 * Closed on purpose: platform error text (Play, Tailscale, the native bridge)
 * never crosses into feature-api. Adapters map their failures onto these
 * categories.
 */
enum class AvailabilityDetail {
    /** Probe answered; the boolean fields carry the result. */
    OK,

    /** Build-time truth says this feature is not part of this APK. */
    NOT_BUNDLED,

    /** The probe failed; the boolean fields are conservative false values. */
    PROBE_ERROR,

    /** The platform or device cannot provide the feature at all. */
    UNSUPPORTED,
}

/**
 * One probe answer for one feature.
 *
 * [installable] folds build-time truth (BundledFeatures.isBundled, issue
 * #24) and runtime preconditions together. [artifactPresent] means an
 * artifact exists and may be used; [artifactVerified] is the stronger
 * crash-recovery check (present and verified complete), and implies
 * [artifactPresent]. [running] is advisory: only restart reconciliation may
 * restore READY from it.
 */
data class FeatureAvailability(
    val installable: Boolean = false,
    val artifactPresent: Boolean = false,
    val artifactVerified: Boolean = artifactPresent,
    val running: Boolean = false,
    val detail: AvailabilityDetail = AvailabilityDetail.OK,
) {
    companion object {
        /** Conservative answer, also used when a source throws. */
        val UNKNOWN: FeatureAvailability =
            FeatureAvailability(detail = AvailabilityDetail.PROBE_ERROR)
    }
}

/**
 * Platform-provided probe, injected into FeatureManager.
 *
 * Pure query: no side effects, never called from a getter, and it must not
 * throw (a failure is reported as [AvailabilityDetail.PROBE_ERROR] with
 * conservative false values). FeatureManager still defends against a
 * throwing implementation. Called once per feature at reconciliation and
 * again on refresh.
 */
fun interface FeatureAvailabilitySource {
    fun snapshot(feature: OptionalFeature): FeatureAvailability
}
