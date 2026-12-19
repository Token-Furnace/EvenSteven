package org.evensteven.phone.googlepush

/**
 * Firebase options for this build, injected from Gradle properties
 * (feature-push-google/build.gradle.kts). Pure data with no Android imports
 * so the honest-availability rule is unit-testable on a plain JVM.
 *
 * Nothing here is committed: the values come from the build invocation or
 * from a local gradle.properties the developer never commits.
 */
data class GooglePushConfig(
    val applicationId: String = "",
    val apiKey: String = "",
    val projectId: String = "",
    val senderId: String = "",
    val storageBucket: String = "",
) {
    /**
     * [GooglePushAvailability.AVAILABLE] only when every field FCM needs to
     * request a token is present; otherwise [GooglePushAvailability.UNAVAILABLE_CONFIGURED].
     */
    val availability: GooglePushAvailability
        get() = if (applicationId.isNotBlank() && apiKey.isNotBlank() &&
            projectId.isNotBlank() && senderId.isNotBlank()
        ) {
            GooglePushAvailability.AVAILABLE
        } else {
            GooglePushAvailability.UNAVAILABLE_CONFIGURED
        }
}
