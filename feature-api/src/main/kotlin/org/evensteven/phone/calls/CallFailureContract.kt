package org.evensteven.phone.calls

/**
 * #833 honest call-failure verdict. Plain-data contract (no Android types) so
 * feature-api + UI can depend on it without a service import. Fields are the
 * exact contract recreated for the wiring slice; the producing/diagnosing side
 * owns population.
 */
data class FailureVerdict(
    val plainMessage: String,
    val exactCode: String,
    val retryAdvice: RetryAdvice,
    val blame: FailureBlame,
    val rawChainEcho: String,
    /** What the network or SIP server said, as received; null when it sent no text. */
    val networkSaid: String? = null,
    /** What Android said about a SIM call, as supplied; null when it gave no text. */
    val androidSaid: String? = null,
) {
    /** True when a received text isn't in the two lines; the message then offers "More info". */
    val hasMoreInfo: Boolean
        get() = listOfNotNull(networkSaid, androidSaid).any { it !in plainMessage && it !in exactCode }
}

enum class RetryAdvice {
    retryNow,
    retryLater,
    doNotRetry,
    unknown,
}

enum class FailureBlame {
    network,
    farEnd,
    phone,
    app,
    none,
}
