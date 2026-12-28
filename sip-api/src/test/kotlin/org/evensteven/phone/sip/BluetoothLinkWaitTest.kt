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
    fun timeoutWithUnconfirmedLinkRechecksOnceThenEndsExactlyOnce() {
        var confirmed = false
        val recheckWait = BluetoothLinkWait({ clock }, { timers += it }, { timers -= it }, { confirmed })
        val recheckEnded = mutableListOf<String>()
        recheckWait.start("a") { end, ms -> recheckEnded += "a ${end.word} $ms" }

        clock = 1000
        val first = timers.single()
        timers.clear() // fired runnable is no longer queued (handler semantics)
        first.run() // first timeout: link unconfirmed -> bounded recheck, no end yet
        assertEquals("should not end on first unconfirmed timeout", emptyList<String>(), recheckEnded)
        assertEquals("a", recheckWait.pendingKey)
        assertEquals("one recheck timer scheduled", 1, timers.size)

        clock = 2000
        val recheck = timers.single()
        timers.clear()
        recheck.run() // recheck window elapsed, still unconfirmed -> end exactly once (bounded fallback)
        assertEquals(listOf("a timeout 2000"), recheckEnded)
        assertNull(recheckWait.pendingKey)
        assertEquals(0, timers.size)
    }

    @Test
    fun timeoutWithLinkConfirmedOnRecheckEndsAsTimeout() {
        var confirmed = false
        val recheckWait = BluetoothLinkWait({ clock }, { timers += it }, { timers -= it }, { confirmed })
        val recheckEnded = mutableListOf<String>()
        recheckWait.start("a") { end, ms -> recheckEnded += "a ${end.word} $ms" }

        clock = 1000
        val first = timers.single(); timers.clear(); first.run() // first timeout: unconfirmed -> recheck
        assertEquals(emptyList<String>(), recheckEnded)
        assertEquals("a", recheckWait.pendingKey)

        confirmed = true
        clock = 1500
        val recheck = timers.single(); timers.clear(); recheck.run() // recheck fires; link now confirmed -> end as timeout (bounded fallback applies)
        assertEquals(listOf("a timeout 1500"), recheckEnded)
        assertNull(recheckWait.pendingKey)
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
