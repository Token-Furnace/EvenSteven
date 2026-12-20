package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the pure carrier MMS result-code mapper and retry/backoff policy.
 *
 * The suite covers every Android MMS_ERROR integer, HTTP 3xx/4xx/5xx overrides,
 * unknown/negative fail-safe behaviour, the exponential backoff curve and its
 * cap, and the max-attempt boundary. It uses only integers and enum categories:
 * no recipients, text, locators or clocks.
 */
class MmsCarrierErrorPolicyTest {

    private data class Expected(
        val send: MmsFailure,
        val transfer: MmsTransferFailure,
        val retryable: Boolean,
    )

    private fun assertClassification(
        code: Int,
        http: Int?,
        expected: Expected,
    ) {
        val failure = MmsCarrierErrorPolicy.classify(MmsCarrierError(code, http))
        assertEquals("send code=$code http=$http", expected.send, failure.sendFailure)
        assertEquals("transfer code=$code http=$http", expected.transfer, failure.transferFailure)
        assertEquals("retryable code=$code http=$http", expected.retryable, failure.retryable)
        assertEquals("terminal code=$code http=$http", !expected.retryable, failure.terminal)
        if (expected.retryable) {
            assertEquals("first-retry delay code=$code http=$http",
                MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS, failure.backoffMs)
        } else {
            assertEquals("terminal delay code=$code http=$http", 0L, failure.backoffMs)
        }
    }

    @Test
    fun exposesTheTwelveAndroidMmsErrorCodes() {
        assertEquals(1, SmsManagerMmsErrorCodes.MMS_ERROR_UNSPECIFIED)
        assertEquals(2, SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_APN)
        assertEquals(3, SmsManagerMmsErrorCodes.MMS_ERROR_UNABLE_CONNECT_MMS)
        assertEquals(4, SmsManagerMmsErrorCodes.MMS_ERROR_HTTP_FAILURE)
        assertEquals(5, SmsManagerMmsErrorCodes.MMS_ERROR_IO_ERROR)
        assertEquals(6, SmsManagerMmsErrorCodes.MMS_ERROR_RETRY)
        assertEquals(7, SmsManagerMmsErrorCodes.MMS_ERROR_CONFIGURATION_ERROR)
        assertEquals(8, SmsManagerMmsErrorCodes.MMS_ERROR_NO_DATA_NETWORK)
        assertEquals(9, SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_SUBSCRIPTION_ID)
        assertEquals(10, SmsManagerMmsErrorCodes.MMS_ERROR_INACTIVE_SUBSCRIPTION)
        assertEquals(11, SmsManagerMmsErrorCodes.MMS_ERROR_DATA_DISABLED)
        assertEquals(12, SmsManagerMmsErrorCodes.MMS_ERROR_MMS_DISABLED_BY_CARRIER)

        val all = listOf(
            SmsManagerMmsErrorCodes.MMS_ERROR_UNSPECIFIED,
            SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_APN,
            SmsManagerMmsErrorCodes.MMS_ERROR_UNABLE_CONNECT_MMS,
            SmsManagerMmsErrorCodes.MMS_ERROR_HTTP_FAILURE,
            SmsManagerMmsErrorCodes.MMS_ERROR_IO_ERROR,
            SmsManagerMmsErrorCodes.MMS_ERROR_RETRY,
            SmsManagerMmsErrorCodes.MMS_ERROR_CONFIGURATION_ERROR,
            SmsManagerMmsErrorCodes.MMS_ERROR_NO_DATA_NETWORK,
            SmsManagerMmsErrorCodes.MMS_ERROR_INVALID_SUBSCRIPTION_ID,
            SmsManagerMmsErrorCodes.MMS_ERROR_INACTIVE_SUBSCRIPTION,
            SmsManagerMmsErrorCodes.MMS_ERROR_DATA_DISABLED,
            SmsManagerMmsErrorCodes.MMS_ERROR_MMS_DISABLED_BY_CARRIER,
        )
        assertEquals(12, all.size)
        assertEquals(12, all.toSet().size)
        assertEquals((1..12).toList(), all.sorted())
    }

    @Test
    fun mapsAllTwelveMmsErrorCodes() {
        assertClassification(
            1, null,
            Expected(MmsFailure.SENDER_UNCERTAIN, MmsTransferFailure.FETCH_FAILED, false),
        )
        assertClassification(
            2, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            3, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            4, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            5, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            6, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            7, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            8, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            9, null,
            Expected(MmsFailure.SUBSCRIPTION_UNKNOWN, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            10, null,
            Expected(MmsFailure.INELIGIBLE, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            11, null,
            Expected(MmsFailure.INELIGIBLE, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            12, null,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.ACCESS_REVOKED, false),
        )
    }

    @Test
    fun http503And429AreRetryableAndOverrideTheMmsCode() {
        assertClassification(
            12, 503,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            2, 429,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 500,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 599,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 302,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 408,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 425,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
    }

    @Test
    fun http410And413And404AreTerminal() {
        assertClassification(
            8, 410,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, false),
        )
        assertClassification(
            6, 413,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.MESSAGE_TOO_LARGE, false),
        )
        assertClassification(
            2, 404,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, false),
        )
        assertClassification(
            2, 403,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, false),
        )
        assertClassification(
            2, 400,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, false),
        )
        assertClassification(
            8, 499,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, false),
        )
    }

    @Test
    fun http2xxAndInvalidStatusDoNotOverrideTheMmsCode() {
        // 2xx and 1xx are successes/informational: the MMS code governs.
        assertClassification(
            8, 200,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            2, 204,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.ACCESS_REVOKED, false),
        )
        assertClassification(
            8, 199,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 100,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        // Zero, negative and out-of-range statuses are not real HTTP statuses:
        // they are ignored and the MMS code governs.
        assertClassification(
            8, 0,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, -1,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 600,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            8, 1000,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.FETCH_FAILED, true),
        )
        assertClassification(
            2, 600,
            Expected(MmsFailure.SEND_FAILED, MmsTransferFailure.ACCESS_REVOKED, false),
        )
    }

    @Test
    fun unknownAndNegativeCodesFailSafeWithoutCrashing() {
        val unknownCodes = listOf(0, -1, Int.MIN_VALUE, 999, 1000, Int.MAX_VALUE)
        for (code in unknownCodes) {
            val failure = MmsCarrierErrorPolicy.classify(code)
            assertEquals("send code=$code", MmsFailure.SENDER_UNCERTAIN, failure.sendFailure)
            assertEquals("transfer code=$code", MmsTransferFailure.FETCH_FAILED, failure.transferFailure)
            assertFalse("retryable code=$code", failure.retryable)
            assertTrue("terminal code=$code", failure.terminal)
            assertEquals("delay code=$code", 0L, failure.backoffMs)
            assertFalse("shouldRetry code=$code attempt 1",
                MmsCarrierErrorPolicy.shouldRetry(failure, 1))
            assertFalse("shouldRetry code=$code max",
                MmsCarrierErrorPolicy.shouldRetry(failure, Int.MAX_VALUE))
        }
    }

    @Test
    fun unknownMmsWithTransientHttpStillRetries() {
        val failure = MmsCarrierErrorPolicy.classify(Int.MIN_VALUE, 503)
        assertEquals(MmsFailure.SEND_FAILED, failure.sendFailure)
        assertEquals(MmsTransferFailure.FETCH_FAILED, failure.transferFailure)
        assertTrue(failure.retryable)
        assertFalse(failure.terminal)
        assertEquals(MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS, failure.backoffMs)
        assertTrue(MmsCarrierErrorPolicy.shouldRetry(failure, 1))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(failure, 4))
    }

    @Test
    fun unknownMmsWithTerminalHttpStaysTerminal() {
        val failure = MmsCarrierErrorPolicy.classify(0, 410)
        assertFalse(failure.retryable)
        assertTrue(failure.terminal)
        assertEquals(0L, failure.backoffMs)
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(failure, 1))
    }

    @Test
    fun backoffIsExponentialAndBounded() {
        assertEquals(100L, backoffMs(1, 100, 1000))
        assertEquals(200L, backoffMs(2, 100, 1000))
        assertEquals(400L, backoffMs(3, 100, 1000))
        assertEquals(800L, backoffMs(4, 100, 1000))
        assertEquals(1000L, backoffMs(5, 100, 1000))
        assertEquals(1000L, backoffMs(6, 100, 1000))
        assertEquals(1000L, backoffMs(Int.MAX_VALUE, 100, 1000))
        // Non-positive attempts are treated as the first attempt.
        assertEquals(100L, backoffMs(0, 100, 1000))
        assertEquals(100L, backoffMs(-5, 100, 1000))
        // Non-positive bounds yield zero rather than throwing.
        assertEquals(0L, backoffMs(3, 0, 1000))
        assertEquals(0L, backoffMs(3, 100, 0))
        // A base above the cap is itself capped.
        assertEquals(1000L, backoffMs(1, 2000, 1000))
        // No overflow for very large bounds.
        assertEquals(Long.MAX_VALUE, backoffMs(Int.MAX_VALUE, Long.MAX_VALUE / 2, Long.MAX_VALUE))
    }

    @Test
    fun defaultBackoffCurveAndCap() {
        assertEquals(500L, backoffMs(1))
        assertEquals(1000L, backoffMs(2))
        assertEquals(2000L, backoffMs(3))
        assertEquals(4000L, backoffMs(4))
        assertEquals(8000L, backoffMs(5))
        assertEquals(8000L, backoffMs(6))
        assertEquals(8000L, backoffMs(Int.MAX_VALUE))
    }

    @Test
    fun terminalFailureHasZeroBackoffAtEveryAttempt() {
        val terminal = MmsCarrierErrorPolicy.classify(2, null)
        assertEquals(0L, terminal.backoffMs)
        assertEquals(0L, backoffMs(terminal, 1))
        assertEquals(0L, backoffMs(terminal, 3))
        assertEquals(0L, backoffMs(terminal, Int.MAX_VALUE))
        assertEquals(0L, backoffMsFor(terminal, 2, 100, 1000))
        assertEquals(0L, MmsCarrierErrorPolicy.backoffMs(terminal, 2, 100, 1000))
    }

    @Test
    fun retryableFailureUsesTheFailureAwareBackoff() {
        val retryable = MmsCarrierErrorPolicy.classify(8, null)
        assertEquals(500L, retryable.backoffMs)
        assertEquals(2000L, backoffMs(retryable, 3, 500, 8000))
        assertEquals(8000L, backoffMs(retryable, 10, 500, 8000))
        assertEquals(1000L, backoffMs(retryable, 2, 500, 1000))
        // A non-positive attempt is treated as the first attempt.
        assertEquals(500L, backoffMs(retryable, 0, 500, 8000))
        assertEquals(8000L, backoffMs(retryable, Int.MAX_VALUE, 500, 8000))
    }

    @Test
    fun shouldRetryHonoursTheAttemptCapAndTerminalFlag() {
        val transient = MmsCarrierErrorPolicy.classify(8, null)
        val terminal = MmsCarrierErrorPolicy.classify(2, null)

        assertTrue(MmsCarrierErrorPolicy.shouldRetry(transient, 1))
        assertTrue(MmsCarrierErrorPolicy.shouldRetry(transient, 2))
        assertTrue(MmsCarrierErrorPolicy.shouldRetry(transient, 3))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 4))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 5))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(terminal, 1))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(terminal, 3))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(terminal, Int.MAX_VALUE))

        // A non-positive attempt is treated as the first attempt.
        assertTrue(MmsCarrierErrorPolicy.shouldRetry(transient, 0))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 0, 1))
        // A non-positive cap retries nothing.
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 1, 0))
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 1, -3))
        // A cap of one means the first attempt is the last.
        assertFalse(MmsCarrierErrorPolicy.shouldRetry(transient, 1, 1))
    }

    @Test
    fun shouldRetryOverloadsAgree() {
        assertTrue(shouldRetry(8, 1))
        assertFalse(shouldRetry(2, 1))
        assertTrue(shouldRetry(8, 1, 4, 503))
        assertFalse(shouldRetry(12, 1, 4, 410))
        assertTrue(shouldRetry(MmsCarrierError(8, 503), 1))
        assertFalse(shouldRetry(MmsCarrierError(12, 410), 1))
        val transient = classify(8, null)
        val terminal = classify(2, null)
        assertTrue(shouldRetry(transient, 1))
        assertFalse(shouldRetry(terminal, 1))
        assertEquals(shouldRetry(transient, 1, 4), MmsCarrierErrorPolicy.shouldRetry(transient, 1, 4))
        assertEquals(shouldRetry(terminal, 1, 4), MmsCarrierErrorPolicy.shouldRetry(terminal, 1, 4))
    }

    @Test
    fun httpStatusBoundariesFollowTheOverrideRule() {
        val cases = mapOf(
            100 to true,   // 1xx: not an override, MMS 8 is retryable
            199 to true,   // 1xx
            299 to true,   // 2xx
            300 to true,   // 3xx retryable
            399 to true,   // 3xx retryable
            400 to false,  // other 4xx terminal
            404 to false,  // terminal
            408 to true,   // timeout retryable
            410 to false,  // terminal
            413 to false,  // terminal
            429 to true,   // rate limited retryable
            499 to false,  // other 4xx terminal
            500 to true,   // 5xx retryable
            599 to true,   // 5xx retryable
            600 to true,   // invalid: ignored, MMS 8 retryable
            0 to true,     // invalid: ignored
            -1 to true,    // invalid: ignored
        )
        for ((http, retryable) in cases) {
            val failure = classify(8, http)
            assertEquals("http=$http retryable", retryable, failure.retryable)
            assertEquals("http=$http terminal", !retryable, failure.terminal)
        }
        // The one transfer-specific HTTP category is 413.
        assertEquals(MmsTransferFailure.MESSAGE_TOO_LARGE, classify(8, 413).transferFailure)
        assertEquals(MmsTransferFailure.FETCH_FAILED, classify(8, 410).transferFailure)
        assertEquals(MmsTransferFailure.FETCH_FAILED, classify(8, 404).transferFailure)
        assertEquals(MmsTransferFailure.FETCH_FAILED, classify(8, 500).transferFailure)
    }

    @Test
    fun mappingHelpersAgreeWithClassify() {
        val codes = (0..20).toList() + listOf(Int.MIN_VALUE, Int.MAX_VALUE)
        val httpStatuses = listOf(null, 0, -1, 100, 204, 301, 404, 408, 410, 413, 429, 500, 599, 600)
        for (code in codes) {
            for (http in httpStatuses) {
                val failure = classify(code, http)
                assertEquals("send code=$code http=$http",
                    mapSendFailure(code, http), failure.sendFailure)
                assertEquals("transfer code=$code http=$http",
                    mapDownloadFailure(code, http), failure.transferFailure)
                assertEquals("retryable code=$code http=$http",
                    MmsCarrierErrorPolicy.isRetryable(failure), failure.retryable)
                assertEquals("terminal code=$code http=$http",
                    MmsCarrierErrorPolicy.isTerminal(failure), failure.terminal)
                if (failure.retryable) {
                    assertTrue("positive delay code=$code http=$http", failure.backoffMs > 0L)
                } else {
                    assertEquals("zero delay code=$code http=$http", 0L, failure.backoffMs)
                }
            }
        }
    }

    @Test
    fun everyClassifiedFailureIsComplementaryAndDeterministic() {
        val codes = (0..30).toList() + listOf(-1, Int.MIN_VALUE, Int.MAX_VALUE)
        val httpStatuses = listOf(null, 204, 302, 404, 408, 413, 429, 503, 600)
        for (code in codes) {
            for (http in httpStatuses) {
                val first = classify(code, http)
                val second = classify(code, http)
                assertEquals("determinism code=$code http=$http", first, second)
                assertTrue("complement code=$code http=$http", first.retryable != first.terminal)
                if (first.retryable) {
                    assertTrue("retry delay code=$code http=$http", first.backoffMs > 0L)
                } else {
                    assertEquals("terminal delay code=$code http=$http", 0L, first.backoffMs)
                }
            }
        }
        assertNotEquals(classify(8, 503), classify(8, 410))
        assertEquals(classify(8, null), classify(8, null))
    }

    @Test
    fun defaultsAreExposedAndConsistent() {
        assertEquals(4, MmsCarrierErrorPolicy.DEFAULT_MAX_ATTEMPTS)
        assertEquals(500L, MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS)
        assertEquals(8000L, MmsCarrierErrorPolicy.DEFAULT_MAX_DELAY_MS)
        assertEquals(4, MmsRetryDefaults.MAX_ATTEMPTS)
        assertEquals(500L, MmsRetryDefaults.BASE_DELAY_MS)
        assertEquals(8000L, MmsRetryDefaults.MAX_DELAY_MS)
        assertEquals(MmsCarrierErrorPolicy.DEFAULT_MAX_ATTEMPTS, MmsRetryDefaults.MAX_ATTEMPTS)
        assertEquals(MmsCarrierErrorPolicy.DEFAULT_BASE_DELAY_MS, MmsRetryDefaults.BASE_DELAY_MS)
        assertEquals(MmsCarrierErrorPolicy.DEFAULT_MAX_DELAY_MS, MmsRetryDefaults.MAX_DELAY_MS)
        assertEquals(MmsCarrierError(8, null), MmsCarrierError(8))
    }
}