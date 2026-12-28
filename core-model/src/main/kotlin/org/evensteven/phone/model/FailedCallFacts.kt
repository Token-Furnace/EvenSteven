package org.evensteven.phone.model

/**
 * What the app itself knows about a failed call, for "More info" (#833; Shri, 24
 * December 2026: beta testers get as much information as possible). Taken when the
 * call fails, because the connection may change before the user looks. Null means
 * that the app doesn't know it; nothing is guessed. Never a password or user name.
 */
data class FailedCallFacts(
    val line: String? = null,
    /** SIP only: "host:port". */
    val server: String? = null,
    /** SIP: "Wi-Fi · TLS". SIM: the mobile network type, "LTE". */
    val connection: String? = null,
) {
    /** Never prints the line or server, so they cannot leak into a log. */
    override fun toString(): String = "FailedCallFacts"
}
