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
)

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
