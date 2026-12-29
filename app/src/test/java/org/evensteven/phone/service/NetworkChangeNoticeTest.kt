package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeNoticeTest {
    @Test
    fun firstNetworkIsNotAChange() {
        val tracker = NetworkChangeTracker()
        assertFalse(tracker.onNetwork(null))
        assertFalse(tracker.onNetwork(1L))
        assertFalse(tracker.onNetwork(1L))
    }

    @Test
    fun everyMoveToAnotherNetworkIsAChange() {
        val tracker = NetworkChangeTracker(1L)
        assertTrue(tracker.onNetwork(2L))
        assertFalse(tracker.onNetwork(2L))
        assertTrue(tracker.onNetwork(1L))
    }

    @Test
    fun offlineAloneIsNotAChangeButTheNextNetworkIs() {
        val tracker = NetworkChangeTracker(1L)
        assertFalse(tracker.onNetwork(null))
        assertTrue(tracker.onNetwork(3L))
    }

    @Test
    fun shownOnlyWithAnInternetLineAndAfterStartUp() {
        assertTrue(NetworkChangeNotice.shouldShow(true, 600_000L))
        assertFalse(NetworkChangeNotice.shouldShow(false, 600_000L))
        assertFalse(NetworkChangeNotice.shouldShow(true, 30_000L))
    }
}
