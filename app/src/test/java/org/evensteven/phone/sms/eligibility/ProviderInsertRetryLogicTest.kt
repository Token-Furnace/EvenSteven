package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.sms.InsertFailureKind
import org.evensteven.phone.sms.InsertRetryLogic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retry-once rule for provider inserts (Shri/claude, issue #1298): retry
 * exactly once, only for null-URI/exception failures after an empty lookup
 * proves the row is absent — never after a verify mismatch, never when a
 * row was found or the lookup itself is unavailable.
 */
class ProviderInsertRetryLogicTest {

    @Test
    fun retryOnceAfterEmptyLookupForNullUriAndException() {
        assertTrue(InsertRetryLogic.shouldRetry(InsertFailureKind.NULL_OR_INVALID_URI, InsertRetryLogic.Lookup.EMPTY))
        assertTrue(InsertRetryLogic.shouldRetry(InsertFailureKind.PROVIDER_EXCEPTION, InsertRetryLogic.Lookup.EMPTY))
    }

    @Test
    fun neverRetryAfterVerifyMismatchOrDeterministicFailure() {
        assertFalse(InsertRetryLogic.shouldRetry(InsertFailureKind.VERIFY_MISMATCH, InsertRetryLogic.Lookup.EMPTY))
        assertFalse(InsertRetryLogic.shouldRetry(InsertFailureKind.DETERMINISTIC, InsertRetryLogic.Lookup.EMPTY))
    }

    @Test
    fun neverRetryWhenRowFoundOrLookupUnavailable() {
        for (kind in InsertFailureKind.entries) {
            assertFalse(InsertRetryLogic.shouldRetry(kind, InsertRetryLogic.Lookup.FOUND))
            assertFalse(InsertRetryLogic.shouldRetry(kind, InsertRetryLogic.Lookup.UNAVAILABLE))
        }
    }
}
