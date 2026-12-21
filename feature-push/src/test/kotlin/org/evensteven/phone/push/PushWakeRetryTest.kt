package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushWakeRetryTest {

    @Test
    fun nextDelayMs_returnsExactSequence() {
        assertEquals(250L, PushWakeRetry.nextDelayMs(0, 0)!!)
        assertEquals(500L, PushWakeRetry.nextDelayMs(1, 250)!!)
        assertEquals(1_000L, PushWakeRetry.nextDelayMs(2, 750)!!)
        assertEquals(2_000L, PushWakeRetry.nextDelayMs(3, 1_750)!!)
    }

    @Test
    fun nextDelayMs_returnsNullAtAttempt4() {
        assertNull(PushWakeRetry.nextDelayMs(4, 3_750))
        assertNull(PushWakeRetry.nextDelayMs(5, 3_750))
    }

    @Test
    fun nextDelayMs_returnsNullWhenElapsedPlusDelayExceedsWindow() {
        // attempt 3 with delay 2000, elapsed 3001 -> would exceed 5001
        assertNull(PushWakeRetry.nextDelayMs(3, 3_001))
    }

    @Test
    fun nextDelayMs_allowsBoundaryElapsedPlusDelayEqualsWindow() {
        // elapsed 3000 + delay 2000 = 5000 exactly, boundary case allowed
        assertEquals(2_000L, PushWakeRetry.nextDelayMs(3, 3_000)!!)
    }

    @Test
    fun nextDelayMs_returnsNullForNegativeElapsed() {
        assertNull(PushWakeRetry.nextDelayMs(0, -1))
    }

    @Test
    fun nextDelayMs_returnsNullForNegativeAttempt() {
        assertNull(PushWakeRetry.nextDelayMs(-1, 0))
    }

    @Test
    fun wakeState_preservesExistingFieldsOnSuccess() {
        val previous = PushRuntimeState(
            active = true,
            connected = true,
            endpointUrl = "https://example.com/push",
            statusDetail = "connected"
        )
        val now = System.currentTimeMillis()
        val result = PushWakeRetry.wakeState(previous, now, started = true)

        assertEquals(previous.active, result.active)
        assertEquals(previous.connected, result.connected)
        assertEquals(previous.endpointUrl, result.endpointUrl)
        assertEquals(previous.statusDetail, result.statusDetail)
        assertEquals(now, result.lastWakeAtMs)
        assertEquals(true, result.lastWakeOk)
        assertEquals("", result.lastWakeError)
    }

    @Test
    fun wakeState_setsErrorFieldsOnFailure() {
        val previous = PushRuntimeState(
            active = false,
            connected = false,
            endpointUrl = "",
            statusDetail = "starting"
        )
        val now = System.currentTimeMillis()
        val result = PushWakeRetry.wakeState(previous, now, started = false)

        assertEquals(previous.active, result.active)
        assertEquals(previous.connected, result.connected)
        assertEquals(previous.endpointUrl, result.endpointUrl)
        assertEquals(previous.statusDetail, result.statusDetail)
        assertEquals(now, result.lastWakeAtMs)
        assertEquals(false, result.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_DENIED, result.lastWakeError)
    }

    @Test
    fun retryExhausted_returnsTrueAtBoundary() {
        // attempt 4 is the first exhausted (0-3 are valid)
        assertTrue(PushWakeRetry.retryExhausted(4, 0))
        assertTrue(PushWakeRetry.retryExhausted(5, 0))
    }

    @Test
    fun retryExhausted_returnsFalseBeforeBoundary() {
        assertFalse(PushWakeRetry.retryExhausted(0, 0))
        assertFalse(PushWakeRetry.retryExhausted(1, 0))
        assertFalse(PushWakeRetry.retryExhausted(2, 0))
        assertFalse(PushWakeRetry.retryExhausted(3, 0))
    }

    @Test
    fun retryExhausted_agreesWithNextDelayOnWindowExpiry() {
        // attempt 3 would still be in range, but 4000 + 2000 exceeds the window.
        assertEquals(true, PushWakeRetry.retryExhausted(3, 4_000))
        assertEquals(null, PushWakeRetry.nextDelayMs(3, 4_000))
        // Boundary: elapsed+delay == window is still allowed.
        assertFalse(PushWakeRetry.retryExhausted(3, 3_000))
    }

    @Test
    fun retryStartAllowed_boundaries() {
        assertTrue(PushWakeRetry.retryStartAllowed(0))
        assertTrue(PushWakeRetry.retryStartAllowed(5_000))
        assertFalse(PushWakeRetry.retryStartAllowed(5_001))
        assertFalse(PushWakeRetry.retryStartAllowed(-1))
    }

    @Test
    fun retryStartAllowed_lastAttemptIsLegalEvenThoughNoFurtherDelayFits() {
        // The 2 s attempt is scheduled at elapsed 1750 and fires at 3750: a
        // start there is inside the window, but nextDelayMs(3, 3750) is null
        // because 3750 + 2000 > 5000. The fire-time guard must ask whether the
        // start is still legal, not whether another full delay would fit.
        assertTrue(PushWakeRetry.retryStartAllowed(3_750))
        assertNull(PushWakeRetry.nextDelayMs(3, 3_750))
    }

    @Test
    fun retryChain_everyFireTimeStaysInsideWindow() {
        var elapsed = 0L
        for (attempt in PushWakeRetry.RETRY_DELAYS_MS.indices) {
            val delay = PushWakeRetry.nextDelayMs(attempt, elapsed)!!
            elapsed += delay
            assertTrue("attempt $attempt fires at $elapsed", PushWakeRetry.retryStartAllowed(elapsed))
        }
        assertEquals(3_750L, elapsed)
    }

    @Test
    fun wakeWindowAnchor_neverBoundUsesWakeReceipt() {
        assertEquals(120L, PushWakeRetry.wakeWindowAnchorMs(120L, null))
    }

    @Test
    fun wakeWindowAnchor_liveBindWinsWhenLater() {
        assertEquals(900L, PushWakeRetry.wakeWindowAnchorMs(120L, 900L))
        // A newer wake than the bind keeps the wake anchor.
        assertEquals(1_200L, PushWakeRetry.wakeWindowAnchorMs(1_200L, 900L))
    }

    @Test
    fun wakeWindowAnchor_staleBindIsIgnored() {
        // 5000 is still the live boundary; 5001 is spent and must behave like
        // no bind at all, not suppress every retry.
        assertEquals(5_000L, PushWakeRetry.wakeWindowAnchorMs(100L, 5_000L))
        assertEquals(100L, PushWakeRetry.wakeWindowAnchorMs(100L, 5_001L))
    }

    @Test
    fun terminalFailureState_correctsRecordedDispatchSuccess() {
        val previous = PushRuntimeState(
            active = true,
            connected = true,
            endpointUrl = "https://example.com/push",
            statusDetail = "Ready",
            lastWakeAtMs = 1_234L,
            lastWakeOk = true,
            lastWakeError = ""
        )
        val result = PushWakeRetry.terminalFailureState(previous)

        assertEquals(previous.active, result.active)
        assertEquals(previous.connected, result.connected)
        assertEquals(previous.endpointUrl, result.endpointUrl)
        assertEquals(previous.statusDetail, result.statusDetail)
        assertEquals(1_234L, result.lastWakeAtMs)
        assertFalse(result.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_FAILED, result.lastWakeError)
    }

    @Test
    fun terminalFailureState_afterWakeStateKeepsWakeTime() {
        val wake = PushWakeRetry.wakeState(PushRuntimeState(), 42L, started = true)
        val result = PushWakeRetry.terminalFailureState(wake)

        assertFalse(result.lastWakeOk)
        assertEquals(PushWakeRetry.ERROR_FGS_START_FAILED, result.lastWakeError)
        assertEquals(42L, result.lastWakeAtMs)
    }
}
