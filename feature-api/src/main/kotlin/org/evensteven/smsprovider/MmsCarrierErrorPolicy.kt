package org.evensteven.smsprovider

/**
 * Pure carrier MMS result-code and retry/backoff policy (issue #42 adapter
 * slice).
 *
 * The Android MMS stack reports a failure as one of the
 * [SmsManagerMmsErrorCodes] integers and, for HTTP-backed transfers, an
 * optional HTTP status. This file maps that observation onto the repository's
 * existing [MmsFailure] and [MmsTransferFailure] categories and decides
 * whether an automatic retry is safe and how long to wait.
 *
 * The file is pure Kotlin/JVM: it imports nothing from the Android framework,
 * touches no clock, random source, I/O or global state, and never formats user
 * data. Inputs are integers (plus one nullable integer HTTP status); outputs
 * are enum constants and non-negative millisecond values. The same inputs
 * therefore always produce the same outputs, and no recipient, address, message
 * text, locator or exception text can enter or leave this policy.
 *
 * Mapping conventions:
 * * An MMS error code alone is classified by [mmsIsRetryable]. The code is a
 *   carrier-reported definitive result, never an ambiguous throw.
 * * A valid HTTP error status (3xx redirect, 408/425/429 or 5xx) overrides the
 *   MMS code for retryability and for the transfer category. A 2xx/1xx status,
 *   an absent status, or an invalid status (zero, negative or above 599) does
 *   not override.
 * * HTTP 404, 410 and 413 are terminal; other 4xx are terminal; 408/425/429
 *   and 5xx are retryable up to the attempt cap. HTTP 413 also maps to
 *   [MmsTransferFailure.MESSAGE_TOO_LARGE].
 * * Unknown or negative MMS codes, and invalid HTTP statuses, are fail-safe:
 *   they never crash and never claim more knowledge than the caller gave. An
 *   unknown MMS code with no usable HTTP status is terminal
 *   ([MmsFailure.SENDER_UNCERTAIN] / [MmsTransferFailure.FETCH_FAILED]); a
 *   transient HTTP status still overrides it to retryable.
 * * Backoff is bounded exponential: attempt 1 -> base, attempt 2 -> 2*base,
 *   and so on, capped at [DEFAULT_MAX_DELAY_MS]. Terminal failures carry a
 *   zero backoff because they are never retried.
 *
 * | MMS code | send category | transfer category | retry |
 * |---|---|---|---|
 * | 1 UNSPECIFIED | SENDER_UNCERTAIN | FETCH_FAILED | no |
 * | 2 INVALID_APN | SEND_FAILED | ACCESS_REVOKED | no |
 * | 3 UNABLE_CONNECT_MMS | SEND_FAILED | FETCH_FAILED | yes |
 * | 4 HTTP_FAILURE | SEND_FAILED | FETCH_FAILED | yes |
 * | 5 IO_ERROR | SEND_FAILED | FETCH_FAILED | yes |
 * | 6 RETRY | SEND_FAILED | FETCH_FAILED | yes |
 * | 7 CONFIGURATION_ERROR | SEND_FAILED | ACCESS_REVOKED | no |
 * | 8 NO_DATA_NETWORK | SEND_FAILED | FETCH_FAILED | yes |
 * | 9 INVALID_SUBSCRIPTION_ID | SUBSCRIPTION_UNKNOWN | ACCESS_REVOKED | no |
 * | 10 INACTIVE_SUBSCRIPTION | INELIGIBLE | ACCESS_REVOKED | no |
 * | 11 DATA_DISABLED | INELIGIBLE | ACCESS_REVOKED | no |
 * | 12 MMS_DISABLED_BY_CARRIER | SEND_FAILED | ACCESS_REVOKED | no |
 */

/** Integer values of the Android SmsManager MMS_ERROR_* result codes. */
object SmsManagerMmsErrorCodes {
    /** General MMS error. */
    const val MMS_ERROR_UNSPECIFIED = 1

    /** The carrier APN configuration is unusable. */
    const val MMS_ERROR_INVALID_APN = 2

    /** The MMS connection could not be established. */
    const val MMS_ERROR_UNABLE_CONNECT_MMS = 3

    /** An HTTP operation against the carrier failed. */
    const val MMS_ERROR_HTTP_FAILURE = 4

    /** An I/O operation failed. */
    const val MMS_ERROR_IO_ERROR = 5

    /** The carrier asks the sender to retry. */
    const val MMS_ERROR_RETRY = 6

    /** The MMS configuration is invalid or incomplete. */
    const val MMS_ERROR_CONFIGURATION_ERROR = 7

    /** No data network is available. */
    const val MMS_ERROR_NO_DATA_NETWORK = 8

    /** The subscription id is not valid for MMS. */
    const val MMS_ERROR_INVALID_SUBSCRIPTION_ID = 9

    /** The subscription is inactive. */
    const val MMS_ERROR_INACTIVE_SUBSCRIPTION = 10

    /** Mobile data is disabled on the device. */
    const val MMS_ERROR_DATA_DISABLED = 11

    /** The carrier has disabled MMS for the subscription. */
    const val MMS_ERROR_MMS_DISABLED_BY_CARRIER = 12
}

/** Default retry bounds used when a caller does not override them. */
object MmsRetryDefaults {
    /** Total attempts, including the first one. */
    const val MAX_ATTEMPTS: Int = 4

    /** Delay before the first retry. */
    const val BASE_DELAY_MS: Long = 500L

    /** Ceiling for any single delay. */
    const val MAX_DELAY_MS: Long = 8_000L
}

/**
 * One carrier result observation: the MMS result code plus an optional HTTP
 * status. Both fields are plain integers; there is no message, exception or
 * user data. Negative and unknown MMS codes are representable on purpose so
 * the classifier can fail safe instead of rejecting the observation.
 */
data class MmsCarrierError(
    val mmsErrorCode: Int,
    val httpStatusCode: Int? = null,
)

/**
 * The classified form of one [MmsCarrierError].
 *
 * [sendFailure] and [transferFailure] are the two repository category views of
 * the same observation: a send adapter records [sendFailure], a download
 * adapter records [transferFailure]. They are both populated so either adapter
 * can use the result without re-classifying. [retryable] and [terminal] are
 * complementary, and [backoffMs] is the delay before the next retry (the
 * first retry, attempt 1) when [retryable] is true; it is zero when terminal.
 */
data class MmsCarrierFailure(
    val sendFailure: MmsFailure,
    val transferFailure: MmsTransferFailure,
    val retryable: Boolean,
    val terminal: Boolean,
    val backoffMs: Long,
)

/**
 * Pure mapping and retry/backoff policy for carrier MMS result codes.
 *
 * This object owns no state: every function derives its answer from its
 * arguments and the constants below. Callers choose the attempt count and the
 * retry bounds; the defaults are conservative (four total attempts, 500 ms
 * base, 8 s cap).
 */
object MmsCarrierErrorPolicy {

    /** Default total attempts, including the first attempt. */
    const val DEFAULT_MAX_ATTEMPTS: Int = MmsRetryDefaults.MAX_ATTEMPTS

    /** Default delay before the first retry, in milliseconds. */
    const val DEFAULT_BASE_DELAY_MS: Long = MmsRetryDefaults.BASE_DELAY_MS

    /** Default ceiling for one delay, in milliseconds. */
    const val DEFAULT_MAX_DELAY_MS: Long = MmsRetryDefaults.MAX_DELAY_MS

    /**
     * Classify one carrier observation into both repository category views,
     * its retryability and its first-retry delay.
     *
     * A valid HTTP error status takes precedence over the MMS code for
     * retryability and for the transfer category; the send category is
     * [MmsFailure.SEND_FAILED] for any HTTP error. Invalid or absent HTTP
     * statuses leave the MMS code in charge.
     */
    fun classify(error: MmsCarrierError): MmsCarrierFailure {
        val http = httpErrorStatus(error.httpStatusCode)
        val retryable = if (http != null) {
            httpIsRetryable(http)
        } else {
            mmsIsRetryable(error.mmsErrorCode)
        }
        val sendFailure = if (http != null) {
            MmsFailure.SEND_FAILED
        } else {
            sendFailureForCode(error.mmsErrorCode)
        }
        val transferFailure = if (http != null) {
            transferFailureForHttp(http)
        } else {
            transferFailureForCode(error.mmsErrorCode)
        }
        val delay = if (retryable) {
            backoffMs(1, DEFAULT_BASE_DELAY_MS, DEFAULT_MAX_DELAY_MS)
        } else {
            0L
        }
        return MmsCarrierFailure(
            sendFailure = sendFailure,
            transferFailure = transferFailure,
            retryable = retryable,
            terminal = !retryable,
            backoffMs = delay,
        )
    }

    /** Convenience overload: classify an MMS code and optional HTTP status. */
    fun classify(
        mmsErrorCode: Int,
        httpStatusCode: Int? = null,
    ): MmsCarrierFailure = classify(MmsCarrierError(mmsErrorCode, httpStatusCode))

    /** Send-side category for one MMS code and optional HTTP status. */
    fun mapSendFailure(
        mmsErrorCode: Int,
        httpStatusCode: Int? = null,
    ): MmsFailure {
        val http = httpErrorStatus(httpStatusCode)
        return if (http != null) {
            MmsFailure.SEND_FAILED
        } else {
            sendFailureForCode(mmsErrorCode)
        }
    }

    /** Download-side category for one MMS code and optional HTTP status. */
    fun mapDownloadFailure(
        mmsErrorCode: Int,
        httpStatusCode: Int? = null,
    ): MmsTransferFailure {
        val http = httpErrorStatus(httpStatusCode)
        return if (http != null) {
            transferFailureForHttp(http)
        } else {
            transferFailureForCode(mmsErrorCode)
        }
    }

    /** Whether one observation is safe to retry while attempts remain. */
    fun isRetryable(error: MmsCarrierError): Boolean = classify(error).retryable

    /** Whether one observation is terminal (never retryable). */
    fun isTerminal(error: MmsCarrierError): Boolean = classify(error).terminal

    /** Whether a classified failure is safe to retry while attempts remain. */
    fun isRetryable(failure: MmsCarrierFailure): Boolean = failure.retryable

    /** Whether a classified failure is terminal (never retryable). */
    fun isTerminal(failure: MmsCarrierFailure): Boolean = failure.terminal

    /**
     * Bounded exponential delay before the retry following [attempt].
     *
     * [attempt] is the 1-based attempt that just failed, so attempt 1 yields
     * [baseDelayMs], attempt 2 yields twice that, and so on. The result is
     * capped at [maxDelayMs]. A non-positive attempt is treated as one;
     * non-positive base or max values yield zero, and an already-capped base
     * yields the cap. No overflow is possible.
     */
    fun backoffMs(
        attempt: Int,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long {
        if (baseDelayMs <= 0L || maxDelayMs <= 0L) return 0L
        val safeAttempt = attempt.coerceAtLeast(1)
        var delay = baseDelayMs.coerceAtMost(maxDelayMs)
        var remaining = (safeAttempt - 1).toLong()
        while (remaining > 0L && delay < maxDelayMs) {
            val doubled = if (delay > Long.MAX_VALUE / 2L) {
                Long.MAX_VALUE
            } else {
                delay * 2L
            }
            delay = doubled.coerceAtMost(maxDelayMs)
            remaining -= 1L
        }
        return delay
    }

    /**
     * Delay before the retry following [attempt] for an already classified
     * failure. Terminal failures yield zero; retryable failures use
     * [backoffMs] with the same bounds.
     */
    fun backoffMs(
        failure: MmsCarrierFailure,
        attempt: Int,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long =
        if (failure.terminal) {
            0L
        } else {
            backoffMs(attempt, baseDelayMs, maxDelayMs)
        }

    /** Alias of [backoffMs] for a classified failure. */
    fun backoffMsFor(
        failure: MmsCarrierFailure,
        attempt: Int,
        baseDelayMs: Long = DEFAULT_BASE_DELAY_MS,
        maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    ): Long = backoffMs(failure, attempt, baseDelayMs, maxDelayMs)

    /**
     * Whether one failed attempt should be retried.
     *
     * [attempt] is the 1-based attempt that just failed. A terminal failure is
     * never retried; a retryable failure is retried only while
     * [maxAttempts] has not been exhausted (`attempt < maxAttempts`).
     * [maxAttempts] counts total attempts including the one that failed, so
     * with the default four, attempts 1 through 3 are retryable and attempt 4
     * is the last, exhausted attempt. A non-positive [maxAttempts] retries
     * nothing, and a non-positive [attempt] is treated as one.
     */
    fun shouldRetry(
        failure: MmsCarrierFailure,
        attempt: Int,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ): Boolean {
        if (maxAttempts <= 0) return false
        if (!failure.retryable) return false
        val failedAttempt = attempt.coerceAtLeast(1)
        return failedAttempt < maxAttempts
    }

    /** Classify one observation and decide whether to retry that attempt. */
    fun shouldRetry(
        error: MmsCarrierError,
        attempt: Int,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ): Boolean = shouldRetry(classify(error), attempt, maxAttempts)

    /** Convenience overload: MMS code, optional HTTP status, attempt and cap. */
    fun shouldRetry(
        mmsErrorCode: Int,
        attempt: Int,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        httpStatusCode: Int? = null,
    ): Boolean =
        shouldRetry(MmsCarrierError(mmsErrorCode, httpStatusCode), attempt, maxAttempts)

    private fun sendFailureForCode(mmsErrorCode: Int): MmsFailure {
        // Unknown or out-of-range MMS codes are ambiguous: keep the
        // never-auto-resend category instead of guessing SEND_FAILED.
        if (mmsErrorCode < 1 || mmsErrorCode > 12) return MmsFailure.SENDER_UNCERTAIN
        return when (mmsErrorCode) {
            SmsManagerMmsErrorCodes.MMS_ERROR_UNSPECIFIED -> MmsFailure.SENDER_UNCERTAIN
            SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_SUBSCRIPTION_ID ->
                MmsFailure.SUBSCRIPTION_UNKNOWN
            SmsManagerMmsErrorCodes.MMS_ERROR_INACTIVE_SUBSCRIPTION -> MmsFailure.INELIGIBLE
            SmsManagerMmsErrorCodes.MMS_ERROR_DATA_DISABLED -> MmsFailure.INELIGIBLE
            else -> MmsFailure.SEND_FAILED
        }
    }

    private fun transferFailureForCode(mmsErrorCode: Int): MmsTransferFailure {
        return when (mmsErrorCode) {
            SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_APN -> MmsTransferFailure.ACCESS_REVOKED
            SmsManagerMmsErrorCodes.MMS_ERROR_CONFIGURATION_ERROR ->
                MmsTransferFailure.ACCESS_REVOKED
            SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_SUBSCRIPTION_ID ->
                MmsTransferFailure.ACCESS_REVOKED
            SmsManagerMmsErrorCodes.MMS_ERROR_INACTIVE_SUBSCRIPTION ->
                MmsTransferFailure.ACCESS_REVOKED
            SmsManagerMmsErrorCodes.MMS_ERROR_DATA_DISABLED ->
                MmsTransferFailure.ACCESS_REVOKED
            SmsManagerMmsErrorCodes.MMS_ERROR_MMS_DISABLED_BY_CARRIER ->
                MmsTransferFailure.ACCESS_REVOKED
            else -> MmsTransferFailure.FETCH_FAILED
        }
    }

    private fun mmsIsRetryable(mmsErrorCode: Int): Boolean = when (mmsErrorCode) {
        SmsManagerMmsErrorCodes.MMS_ERROR_UNABLE_CONNECT_MMS -> true
        SmsManagerMmsErrorCodes.MMS_ERROR_HTTP_FAILURE -> true
        SmsManagerMmsErrorCodes.MMS_ERROR_IO_ERROR -> true
        SmsManagerMmsErrorCodes.MMS_ERROR_RETRY -> true
        SmsManagerMmsErrorCodes.MMS_ERROR_NO_DATA_NETWORK -> true
        else -> false
    }

    private fun httpErrorStatus(httpStatusCode: Int?): Int? {
        val status = httpStatusCode ?: return null
        if (status in 300..599) return status
        return null
    }

    private fun httpIsRetryable(httpStatusCode: Int): Boolean {
        if (httpStatusCode in 300..399) return true
        if (httpStatusCode == 408 || httpStatusCode == 425 || httpStatusCode == 429) {
            return true
        }
        if (httpStatusCode in 500..599) return true
        return false
    }

    private fun transferFailureForHttp(httpStatusCode: Int): MmsTransferFailure =
        if (httpStatusCode == 413) {
            MmsTransferFailure.MESSAGE_TOO_LARGE
        } else {
            MmsTransferFailure.FETCH_FAILED
        }
}

/** Top-level convenience delegates for [MmsCarrierErrorPolicy]. */
fun classify(error: MmsCarrierError): MmsCarrierFailure =
    MmsCarrierErrorPolicy.classify(error)

/** Top-level convenience overload for [MmsCarrierErrorPolicy.classify]. */
fun classify(
    mmsErrorCode: Int,
    httpStatusCode: Int? = null,
): MmsCarrierFailure = MmsCarrierErrorPolicy.classify(mmsErrorCode, httpStatusCode)

/** Top-level convenience delegate for the send-side category mapping. */
fun mapSendFailure(
    mmsErrorCode: Int,
    httpStatusCode: Int? = null,
): MmsFailure = MmsCarrierErrorPolicy.mapSendFailure(mmsErrorCode, httpStatusCode)

/** Top-level convenience delegate for the download-side category mapping. */
fun mapDownloadFailure(
    mmsErrorCode: Int,
    httpStatusCode: Int? = null,
): MmsTransferFailure = MmsCarrierErrorPolicy.mapDownloadFailure(mmsErrorCode, httpStatusCode)

/** Top-level convenience delegate for [MmsCarrierErrorPolicy.backoffMs]. */
fun backoffMs(
    attempt: Int,
    baseDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS,
    maxDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_MAX_DELAY_MS,
): Long = MmsCarrierErrorPolicy.backoffMs(attempt, baseDelayMs, maxDelayMs)

/** Top-level convenience delegate for the failure-aware backoff overload. */
fun backoffMs(
    failure: MmsCarrierFailure,
    attempt: Int,
    baseDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS,
    maxDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_MAX_DELAY_MS,
): Long = MmsCarrierErrorPolicy.backoffMs(failure, attempt, baseDelayMs, maxDelayMs)

/** Top-level convenience delegate for [MmsCarrierErrorPolicy.backoffMsFor]. */
fun backoffMsFor(
    failure: MmsCarrierFailure,
    attempt: Int,
    baseDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS,
    maxDelayMs: Long = MmsCarrierErrorPolicy.DEFAULT_MAX_DELAY_MS,
): Long = MmsCarrierErrorPolicy.backoffMsFor(failure, attempt, baseDelayMs, maxDelayMs)

/** Top-level convenience delegate for [MmsCarrierErrorPolicy.shouldRetry]. */
fun shouldRetry(
    failure: MmsCarrierFailure,
    attempt: Int,
    maxAttempts: Int = MmsCarrierErrorPolicy.DEFAULT_MAX_ATTEMPTS,
): Boolean = MmsCarrierErrorPolicy.shouldRetry(failure, attempt, maxAttempts)

/** Top-level convenience delegate for the observation-based retry decision. */
fun shouldRetry(
    error: MmsCarrierError,
    attempt: Int,
    maxAttempts: Int = MmsCarrierErrorPolicy.DEFAULT_MAX_ATTEMPTS,
): Boolean = MmsCarrierErrorPolicy.shouldRetry(error, attempt, maxAttempts)

/** Top-level convenience overload for the raw-code retry decision. */
fun shouldRetry(
    mmsErrorCode: Int,
    attempt: Int,
    maxAttempts: Int = MmsCarrierErrorPolicy.DEFAULT_MAX_ATTEMPTS,
    httpStatusCode: Int? = null,
): Boolean = MmsCarrierErrorPolicy.shouldRetry(
    mmsErrorCode,
    attempt,
    maxAttempts,
    httpStatusCode,
)