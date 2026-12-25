package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #864 part 2: AccountStatus.withFailureTime transition table. The SIP account
 * card's "More info" reads failedAtMs, so every transition below is pinned:
 * a fresh or changed ERROR stamps nowMs, a repeated same-error report keeps
 * the first failure's stamp (falling back to nowMs only when the stored stamp
 * is 0), and every non-ERROR report clears to 0.
 */
class AccountStatusFailureTimeTest {

    private fun status(
        state: RegistrationState,
        detail: String = "",
        failedAtMs: Long = 0,
        sipCode: Int? = null
    ): AccountStatus = AccountStatus("acc-1", state, detail, sipCode = sipCode, failedAtMs = failedAtMs)

    private data class Case(
        val label: String,
        val current: AccountStatus,
        val previous: AccountStatus?,
        val nowMs: Long,
        val expectedFailedAtMs: Long
    )

    @Test
    fun transitionTable() {
        val nowMs = 9_000L
        val cases = listOf(
            // ERROR, fresh error: no previous report at all -> stamp nowMs.
            Case(
                "error_no_previous_stamps_now",
                status(RegistrationState.ERROR, "SIP 403 Forbidden"),
                null,
                nowMs,
                nowMs
            ),
            // ERROR, previous alive but not ERROR (e.g. registered) -> new failure stamps nowMs.
            Case(
                "error_previous_not_error_stamps_now",
                status(RegistrationState.ERROR, "SIP 403 Forbidden"),
                status(RegistrationState.REGISTERED, "ok", failedAtMs = 7_000),
                nowMs,
                nowMs
            ),
            // ERROR, previous ERROR but a DIFFERENT detail -> changed error stamps nowMs.
            Case(
                "error_previous_other_detail_stamps_now",
                status(RegistrationState.ERROR, "SIP 403 Forbidden"),
                status(RegistrationState.ERROR, "SIP 408 timeout", failedAtMs = 1_000),
                nowMs,
                nowMs
            ),
            // ERROR repeating the SAME error -> keep the FIRST failure time, never refresh.
            Case(
                "error_same_error_keeps_previous_stamp",
                status(RegistrationState.ERROR, "SIP 403 Forbidden"),
                status(RegistrationState.ERROR, "SIP 403 Forbidden", failedAtMs = 5_000),
                nowMs,
                5_000
            ),
            // ERROR repeating the SAME error whose stamp was lost (0) -> nowMs so it is never missing.
            Case(
                "error_same_error_zero_stamp_falls_back_to_now",
                status(RegistrationState.ERROR, "SIP 403 Forbidden"),
                status(RegistrationState.ERROR, "SIP 403 Forbidden", failedAtMs = 0),
                nowMs,
                nowMs
            ),
            // Non-ERROR clears, whatever the previous report said.
            Case(
                "registered_clears",
                status(RegistrationState.REGISTERED, "ok"),
                status(RegistrationState.ERROR, "SIP 403 Forbidden", failedAtMs = 5_000),
                nowMs,
                0
            ),
            Case(
                "unregistered_clears",
                status(RegistrationState.UNREGISTERED),
                status(RegistrationState.ERROR, "SIP 403 Forbidden", failedAtMs = 5_000),
                nowMs,
                0
            ),
            Case(
                "registering_clears",
                status(RegistrationState.REGISTERING, "trying"),
                status(RegistrationState.ERROR, "SIP 403 Forbidden", failedAtMs = 5_000),
                nowMs,
                0
            ),
            // Non-ERROR with no previous report clears the default too (idempotent).
            Case(
                "registered_no_previous_stays_zero",
                status(RegistrationState.REGISTERED, "ok"),
                null,
                nowMs,
                0
            )
        )
        cases.forEach { c ->
            val stamped = c.current.withFailureTime(c.previous, c.nowMs)
            assertEquals(c.label, c.expectedFailedAtMs, stamped.failedAtMs)
        }
    }

    @Test
    fun stampKeepsOtherFields() {
        val current = AccountStatus(
            accountId = "acc-9",
            state = RegistrationState.ERROR,
            detail = "SIP 503 Service Unavailable",
            sipCode = 503,
            sipPhrase = "Service Unavailable",
            signInAuthSent = true,
            failedAtMs = 0
        )
        val stamped = current.withFailureTime(null, 12_345L)
        assertEquals("acc-9", stamped.accountId)
        assertEquals(RegistrationState.ERROR, stamped.state)
        assertEquals("SIP 503 Service Unavailable", stamped.detail)
        assertEquals(503, stamped.sipCode)
        assertEquals("Service Unavailable", stamped.sipPhrase)
        assertTrue(stamped.signInAuthSent)
        assertEquals(12_345L, stamped.failedAtMs)
    }

    @Test
    fun sameErrorKeepsStampAcrossRepeats() {
        // Three repeats of the same error: the stamp stays the first failure's.
        val first = status(RegistrationState.ERROR, "auth rejected", failedAtMs = 0)
            .withFailureTime(null, 1_000L)
        assertEquals(1_000L, first.failedAtMs)
        val second = first.withFailureTime(first, 2_000L)
        assertEquals(1_000L, second.failedAtMs)
        val third = second.withFailureTime(second, 3_000L)
        assertEquals(1_000L, third.failedAtMs)
        // A different error restarts the clock.
        val other = second.copy(detail = "SIP 408 timeout").withFailureTime(second, 4_000L)
        assertEquals(4_000L, other.failedAtMs)
        // Recovery clears, a fresh failure stamps again.
        val recovered = other.copy(state = RegistrationState.REGISTERED).withFailureTime(other, 5_000L)
        assertEquals(0L, recovered.failedAtMs)
        val failedAgain = recovered.copy(state = RegistrationState.ERROR, detail = "auth rejected")
            .withFailureTime(recovered, 6_000L)
        assertEquals(6_000L, failedAgain.failedAtMs)
    }

    @Test
    fun defaultedFieldIsZeroAndConstructorsKeepWorking() {
        val plain = AccountStatus("acc-1")
        assertEquals(0L, plain.failedAtMs)
        val threeArg = AccountStatus("acc-1", RegistrationState.ERROR, "boom")
        assertEquals(0L, threeArg.failedAtMs)
        val copied = threeArg.copy(state = RegistrationState.REGISTERED)
        assertEquals(0L, copied.failedAtMs)
    }
}
