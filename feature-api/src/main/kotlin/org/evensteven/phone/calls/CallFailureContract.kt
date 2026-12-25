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
    /** SIM call: what the mobile network said, as received; null when it sent no text. */
    val networkSaid: String? = null,
    /** What Android said about a SIM call, as supplied; null when it gave no text. */
    val androidSaid: String? = null,
    /** SIP call: what the server said, as received; null when it sent no text. */
    val serverSaid: String? = null,
    /** More lines for "More info", translated and ready to show, such as the line and the time. */
    val details: List<String> = emptyList(),
) {
    /** True when there is more to show than the two lines; the message then offers "More info". */
    val hasMoreInfo: Boolean
        get() = details.isNotEmpty() ||
            listOfNotNull(networkSaid, androidSaid, serverSaid).any { it !in plainMessage && it !in exactCode }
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
