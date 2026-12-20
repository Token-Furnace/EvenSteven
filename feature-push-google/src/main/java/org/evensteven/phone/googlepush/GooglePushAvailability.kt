package org.evensteven.phone.googlepush

/**
 * What this build can honestly do with Google push.
 *
 * The provider never reports success it did not have: a build without
 * Firebase options says [UNAVAILABLE_CONFIGURED] and registers nothing.
 */
enum class GooglePushAvailability {
    /** Firebase options are present; a token can be requested. */
    AVAILABLE,

    /**
     * Google push is compiled into this build, but no Firebase
     * configuration was supplied at build time (no -PgooglePushAppId /
     * -PgooglePushApiKey / -PgooglePushProjectId / -PgooglePushSenderId),
     * so no token can be requested.
     */
    UNAVAILABLE_CONFIGURED;

    val isAvailable: Boolean get() = this == AVAILABLE
}
