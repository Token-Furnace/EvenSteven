package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Registration retry after the 6-attempt ladder: recovery must keep
 * retrying forever at the capped interval, one distinct log line per try.
 *
 * Pins the pure seam [linphoneRecoveryLogLine] on top of
 * [TransportLivenessPolicy.reregisterDelayMs] (the single ladder source
 * shared with baresip, #762).
 */
class LinphoneRecoveryRetryTest {

    @Test
    fun fastAttemptsKeepTheHistoricalLogLines() {
        // The first six keep the exact text the S20/S25 device evidence greps.
        val expected = mapOf(
            1 to "auto-recovering from SIP 503 in 0s (attempt 1/6)",
            2 to "auto-recovering from SIP 503 in 3s (attempt 2/6)",
            3 to "auto-recovering from SIP 503 in 6s (attempt 3/6)",
            4 to "auto-recovering from SIP 503 in 12s (attempt 4/6)",
            5 to "auto-recovering from SIP 503 in 20s (attempt 5/6)",
            6 to "auto-recovering from SIP 503 in 30s (attempt 6/6)",
        )
        for ((attempt, line) in expected) {
            assertEquals("attempt $attempt", line, linphoneRecoveryLogLine(503, attempt))
        }
    }

    @Test
    fun attemptsBeyondTheFastLadderKeepRetryingAtTheCap() {
        for (attempt in listOf(7, 8, 9, 42, 1_000)) {
            assertEquals(
                "attempt $attempt never backs off past the cap",
                30_000L,
                TransportLivenessPolicy.reregisterDelayMs(attempt),
            )
            val line = linphoneRecoveryLogLine(503, attempt)
            assertTrue("attempt $attempt is logged", "attempt $attempt" in line)
            assertTrue("attempt $attempt is marked capped: $line", "capped" in line)
            assertTrue("attempt $attempt retries at 30s: $line", "in 30s" in line)
        }
    }

    @Test
    fun everyAttemptGetsItsOwnLine() {
        val lines = (7..60).map { linphoneRecoveryLogLine(503, it) }
        assertEquals("one line per try, no duplicates", lines.size, lines.toSet().size)
    }

    @Test
    fun theCappedRungReArmsItselfAtTheCap() {
        // Attempts after the fast ladder always produce the next rung...
        for (attempt in listOf(7, 8, 9, 42, 1_000)) {
            val retry = linphoneCappedRetry(attempt, 503, accountPresent = true, coreStateIsOk = false)
            assertTrue("attempt $attempt must re-arm", retry != null)
            retry!!
            assertEquals(attempt + 1, retry.nextAttempt)
            assertEquals(
                "attempt ${retry.nextAttempt} waits the cap",
                30_000L,
                TransportLivenessPolicy.reregisterDelayMs(retry.nextAttempt),
            )
            assertTrue("attempt ${retry.nextAttempt} is logged", "attempt ${retry.nextAttempt}" in retry.logLine)
        }
    }

    @Test
    fun theFastLadderStaysCallbackDriven() {
        // 1..6 are scheduled by the Failed callback path, never self-armed:
        // no extra REGISTER is sent between ladder rungs.
        for (attempt in 1..TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS) {
            assertEquals(null, linphoneCappedRetry(attempt, 503, accountPresent = true, coreStateIsOk = false))
        }
    }

    @Test
    fun aCappedRetryStopsOnlyWhenTheAccountIsGoneOrOk() {
        assertEquals(null, linphoneCappedRetry(7, 503, accountPresent = false, coreStateIsOk = false))
        assertEquals(null, linphoneCappedRetry(7, 503, accountPresent = true, coreStateIsOk = true))
    }

    @Test
    fun thereIsNoGiveUpOutcome() {
        // A huge attempt count still yields a scheduled retry at the cap:
        // the function has no null/stop result by construction.
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(Int.MAX_VALUE))
        assertTrue("capped" in linphoneRecoveryLogLine(503, Int.MAX_VALUE))
    }

    @Test
    fun jitterAppliesOnlyAfterTheFastLadder() {
        // The historical evidence lines (attempts 1..6) keep their exact delay.
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(6, jitterMs = 5_000L))
        // Capped rungs add the (clamped) spread.
        assertEquals(35_000L, TransportLivenessPolicy.reregisterDelayMs(7, jitterMs = 5_000L))
        assertEquals(35_000L, TransportLivenessPolicy.reregisterDelayMs(7, jitterMs = 999_999L))
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(7, jitterMs = -5L))
        assertTrue("in 35s" in linphoneRecoveryLogLine(503, 7, 5_000L))
    }

    @Test
    fun jitterIsDeterministicPerAccountAndBounded() {
        for (id in listOf("acct-1", "808f3b", "", "x".repeat(100))) {
            val jitter = linphoneRecoveryJitterMs(id)
            assertTrue("bounded: $jitter", jitter in 0 until TransportLivenessPolicy.REREGISTER_JITTER_MS)
            assertEquals("stable for the same account", jitter, linphoneRecoveryJitterMs(id))
        }
    }

    @Test
    fun rebindCadenceKeepsFastRungsAndSpreadsTheCappedOnes() {
        for (attempt in 1..TransportLivenessPolicy.REREGISTER_FAST_ATTEMPTS) {
            assertTrue("fast rung $attempt rebinds", linphoneShouldRebind(attempt))
        }
        for (attempt in 7 until CAPPED_REBIND_EVERY) {
            assertFalse("capped rung $attempt must not rebind", linphoneShouldRebind(attempt))
        }
        assertTrue(linphoneShouldRebind(CAPPED_REBIND_EVERY))
        assertTrue(linphoneShouldRebind(2 * CAPPED_REBIND_EVERY))
        assertFalse(linphoneShouldRebind(CAPPED_REBIND_EVERY + 1))
    }

    @Test
    fun theAttemptCounterNeverWrapsIntoTheImmediateRung() {
        val retry = linphoneCappedRetry(Int.MAX_VALUE, 503, accountPresent = true, coreStateIsOk = false)
        assertTrue(retry != null)
        assertEquals(Int.MAX_VALUE, retry!!.nextAttempt)
        assertEquals(30_000L, TransportLivenessPolicy.reregisterDelayMs(retry.nextAttempt))
    }
}
