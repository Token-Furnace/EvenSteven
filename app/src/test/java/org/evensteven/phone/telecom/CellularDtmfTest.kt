package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

class CellularDtmfTest {
    private val events = mutableListOf<String>()
    private val timers = mutableListOf<Runnable>()
    private val dtmf = CellularDtmf<String>(
        play = { call, digit -> events += "$call:$digit" },
        stop = { call -> events += "$call:stop" },
        schedule = { task, delay ->
            assertEquals(180L, delay)
            timers.add(task)
        },
    )

    @Test
    fun oldTimerCannotTruncateNextDigit() {
        dtmf.send("a", '5')
        dtmf.send("a", '6')
        timers.first().run()
        assertEquals(listOf("a:5", "a:stop", "a:6"), events)
        timers.last().run()
        assertEquals(listOf("a:5", "a:stop", "a:6", "a:stop"), events)
    }

    @Test
    fun switchingCallsStopsPreviousToneAndTeardownStopsCurrentToneOnce() {
        dtmf.send("a", '*')
        dtmf.send("b", '#')
        dtmf.disconnected("a")
        dtmf.finish()
        timers.forEach { it.run() }
        assertEquals(listOf("a:*", "a:stop", "b:#", "b:stop"), events)
    }

    @Test
    fun disconnectedCallGetsNoDelayedCommand() {
        dtmf.send("a", '0')
        dtmf.disconnected("a")
        timers.single().run()
        assertEquals(listOf("a:0"), events)
    }

    @Test
    fun disconnectingAnEqualButDistinctCallKeepsTheActiveTimer() {
        val active = String(charArrayOf('a'))
        val other = String(charArrayOf('a'))

        dtmf.send(active, '1')
        dtmf.disconnected(other)
        timers.single().run()

        assertEquals(listOf("a:1", "a:stop"), events)
    }

    @Test
    fun unsupportedDigitDoesNotInterruptTone() {
        dtmf.send("a", '9')
        dtmf.send("a", 'x')
        timers.single().run()
        assertEquals(listOf("a:9", "a:stop"), events)
    }

    @Test
    fun failedSchedulingStopsToneImmediately() {
        val tones = CellularDtmf<String>(
            play = { call, digit -> events += "$call:$digit" },
            stop = { events += "$it:stop" },
            schedule = { _, _ -> false },
        )
        tones.send("a", '1')
        tones.finish()
        assertEquals(listOf("a:1", "a:stop"), events)
    }
}
