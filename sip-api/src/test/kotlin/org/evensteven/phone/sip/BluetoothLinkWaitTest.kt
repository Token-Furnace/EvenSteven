package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BluetoothLinkWaitTest {
    private var clock = 0L
    private val timers = mutableListOf<Runnable>()
    private val ended = mutableListOf<String>()
    private val wait = BluetoothLinkWait({ clock }, { timers += it }, { timers -= it })

    private fun start(key: String) = wait.start(key) { end, ms -> ended += "$key ${end.word} $ms, waiting=${wait.pendingKey}" }

    @Test
    fun linkUpEndsTheWaitOnceAndStopsTheTimer() {
        start("a"); clock = 240
        wait.finish(BluetoothLinkWait.End.LINK_UP)
        wait.finish(BluetoothLinkWait.End.LINK_UP)
        assertEquals(listOf("a link up 240, waiting=null"), ended)
        assertEquals(0, timers.size)
    }

    @Test
    fun aHeadsetThatNeverConfirmsEndsAsTimeout() {
        start("a"); clock = 1000
        timers.single().run()
        assertEquals(listOf("a timeout 1000, waiting=null"), ended)
        assertNull(wait.pendingKey)
    }

    @Test
    fun aSecondCallGivesTheFirstItsDeviceAndThenWaitsItself() {
        start("a"); clock = 300
        start("b")
        assertEquals(listOf("a another call waits 300, waiting=null"), ended)
        assertEquals("b", wait.pendingKey)
        clock = 500
        wait.finish(BluetoothLinkWait.End.LINK_UP)
        assertEquals("b link up 200, waiting=null", ended.last())
        assertEquals(2, ended.size)
    }

    @Test
    fun theFirstCallsLateTimerDoesNotEndTheSecondCallsWait() {
        start("a")
        val late = timers.single()
        start("b")
        late.run()
        assertEquals("b", wait.pendingKey)
        assertEquals(1, ended.size)
    }

    @Test
    fun aCancelledWaitNeverReports() {
        start("a")
        val late = timers.single()
        wait.cancel()
        late.run()
        assertEquals(emptyList<String>(), ended)
        assertNull(wait.pendingKey)
    }
}
