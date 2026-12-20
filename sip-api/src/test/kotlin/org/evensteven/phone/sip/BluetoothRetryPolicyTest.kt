package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.AudioRoute

class BluetoothRetryPolicyTest {

    @Test
    fun shouldRefreshNeverRefreshedAllowsTheRefresh() {
        assertTrue(BluetoothRetryPolicy.shouldRefresh(nowMs = 5000L, lastRefreshMs = null))
    }

    @Test
    fun shouldRefreshJustInsideTheIntervalRefusesTheRefresh() {
        // 1499 ms since the last refresh: below REFRESH_INTERVAL_MS (1500).
        assertFalse(BluetoothRetryPolicy.shouldRefresh(nowMs = 5000L, lastRefreshMs = 3501L))
    }

    @Test
    fun shouldRefreshExactlyAtTheIntervalAllowsTheRefresh() {
        // 1500 ms since the last refresh: the boundary itself refreshes (>=).
        assertTrue(BluetoothRetryPolicy.shouldRefresh(nowMs = 5000L, lastRefreshMs = 3500L))
    }

    @Test
    fun shouldRefreshPastTheIntervalAllowsTheRefresh() {
        assertTrue(BluetoothRetryPolicy.shouldRefresh(nowMs = 5001L, lastRefreshMs = 3500L))
    }

    @Test
    fun shouldRefreshBackwardsClockSkewNeverRefreshes() {
        // nowMs before lastRefreshMs: negative elapsed, below the interval.
        assertFalse(BluetoothRetryPolicy.shouldRefresh(nowMs = 1000L, lastRefreshMs = 5000L))
    }

    @Test
    fun retryDelayMsZeroElapsedKeepsTheFullInterval() {
        assertEquals(1500L, BluetoothRetryPolicy.retryDelayMs(nowMs = 5000L, lastRefreshMs = 5000L))
    }

    @Test
    fun retryDelayMsShrinksWithElapsedTime() {
        assertEquals(1100L, BluetoothRetryPolicy.retryDelayMs(nowMs = 5400L, lastRefreshMs = 5000L))
        assertEquals(1L, BluetoothRetryPolicy.retryDelayMs(nowMs = 6499L, lastRefreshMs = 5000L))
    }

    @Test
    fun retryDelayMsReachesZeroExactlyAtTheInterval() {
        assertEquals(0L, BluetoothRetryPolicy.retryDelayMs(nowMs = 6500L, lastRefreshMs = 5000L))
    }

    @Test
    fun retryDelayMsPastTheIntervalIsFlooredAtZero() {
        assertEquals(0L, BluetoothRetryPolicy.retryDelayMs(nowMs = 10000L, lastRefreshMs = 5000L))
    }

    @Test
    fun retryDelayMsNullLastRefreshCountsAsZeroAndFloorsPast1500() {
        assertEquals(1500L, BluetoothRetryPolicy.retryDelayMs(nowMs = 0L, lastRefreshMs = null))
        assertEquals(500L, BluetoothRetryPolicy.retryDelayMs(nowMs = 1000L, lastRefreshMs = null))
        // nowMs past the interval with no refresh at all: floored at 0 (old ?: 0L base).
        assertEquals(0L, BluetoothRetryPolicy.retryDelayMs(nowMs = 5000L, lastRefreshMs = null))
    }

    @Test
    fun retryDelayMsBackwardsSkewKeepsTheFullIntervalPlusTheSkew() {
        // Old engine formula had no upper clamp: nowMs before lastRefreshMs must keep
        // interval + skew exactly (2400 = 1500 + 900), not clamp to the interval.
        assertEquals(2400L, BluetoothRetryPolicy.retryDelayMs(nowMs = 100L, lastRefreshMs = 1000L))
    }

    @Test
    fun retrySchedulesOnlyForBluetoothWithRetryAllowedAndActiveCall() {
        assertTrue(
            BluetoothRetryPolicy.shouldScheduleRetry(
                AudioRoute.BLUETOOTH,
                mayRetry = true,
                keyActive = true
            )
        )
    }

    @Test
    fun retryNeverSchedulesForNonBluetoothRoutes() {
        listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.WIRED_HEADSET).forEach { route ->
            assertFalse(
                BluetoothRetryPolicy.shouldScheduleRetry(route, mayRetry = true, keyActive = true)
            )
        }
    }

    @Test
    fun retryNeverSchedulesWhenRetryIsNotAllowed() {
        assertFalse(
            BluetoothRetryPolicy.shouldScheduleRetry(
                AudioRoute.BLUETOOTH,
                mayRetry = false,
                keyActive = true
            )
        )
    }

    @Test
    fun retryNeverSchedulesWhenTheCallSideIsNotActive() {
        assertFalse(
            BluetoothRetryPolicy.shouldScheduleRetry(
                AudioRoute.BLUETOOTH,
                mayRetry = true,
                keyActive = false
            )
        )
    }
}
