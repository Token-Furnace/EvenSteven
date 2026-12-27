package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRefreshSchedulerTest {

    @Test
    fun `0ms none pending schedules target=now`() {
        // When there is no pending refresh and delay is 0ms,
        // the target uptime should be now (0 + 0).
        val target = NetworkRefreshScheduler.targetUptimeMs(0L, 0L)
        assertTrue("targetUptimeMs(0, 0) should be 0L", target == 0L)
    }

    @Test
    fun `1200ms does not replace pending 0ms`() {
        // When pending target is 0ms and new target is 1200ms,
        // shouldReplace should return false (do not replace).
        val result = NetworkRefreshScheduler.shouldReplace(0L, 1200L)
        assertFalse("shouldReplace(0, 1200) should be false", result)
    }

    @Test
    fun `1200ms none pending schedules`() {
        // When there is no pending refresh (null) and new target is 1200ms,
        // shouldReplace should return true (schedule).
        val result = NetworkRefreshScheduler.shouldReplace(null, 1200L)
        assertTrue("shouldReplace(null, 1200) should be true", result)
    }

    @Test
    fun `0ms replaces pending 1200ms`() {
        // When pending target is 1200ms and new target is 0ms,
        // shouldReplace should return true (new 0ms replaces pending 1200ms).
        val result = NetworkRefreshScheduler.shouldReplace(1200L, 0L)
        assertTrue("shouldReplace(1200, 0) should be true", result)
    }
}