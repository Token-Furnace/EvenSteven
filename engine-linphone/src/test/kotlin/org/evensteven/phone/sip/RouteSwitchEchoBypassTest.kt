package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSwitchEchoBypassTest {
    private class Call(var enabled: Boolean = true)

    private data class Timer(val task: Runnable, val dueAtMs: Long, val delayMs: Long, var cancelled: Boolean = false)

    private class Fixture {
        var nowMs = 0L
        val active = mutableMapOf<String, Call>()
        val timers = mutableListOf<Timer>()
        var acceptSchedules = true
        var refusedEnables = 0
        var failures = 0
        var setterWrites = 0

        val bypass = RouteSwitchEchoBypass<Call>(
            now = { nowMs },
            schedule = { task, delayMs ->
                timers += Timer(task, nowMs + delayMs, delayMs)
                acceptSchedules
            },
            cancel = { task -> timers.filter { it.task === task }.forEach { it.cancelled = true } },
            isCurrent = { key, call -> active[key] === call },
            enabled = { call -> call.enabled },
            setEnabled = { call, value ->
                setterWrites += 1
                if (value && refusedEnables > 0) {
                    refusedEnables -= 1
                    throw IllegalStateException("injected restore refusal")
                } else {
                    call.enabled = value
                }
            },
            onFailure = { failures += 1 },
        )

        fun add(key: String, call: Call = Call()): Call {
            active[key] = call
            return call
        }

        fun switch(key: String, call: Call, changing: Boolean = true, running: Boolean = true, builtIn: Boolean = false) {
            bypass.beforeChange(key, call, changing, running, builtIn)
        }

        fun fireDue(index: Int) {
            assertTrue("timer $index fired before its due time", nowMs >= timers[index].dueAtMs)
            timers[index].task.run()
        }

        fun fireCancelledStale(index: Int) {
            assertTrue("timer $index is not cancelled", timers[index].cancelled)
            timers[index].task.run()
        }

        fun runDue() {
            timers.indices.filter { !timers[it].cancelled && nowMs >= timers[it].dueAtMs }
                .toList().forEach { fireDue(it) }
        }
    }

    @Test
    fun realSwitchDisablesAndRestoresAfterQuietWindow() {
        val f = Fixture()
        val call = f.add("a")

        f.switch("a", call)

        assertFalse(call.enabled)
        assertEquals(800L, f.timers.single().delayMs)
        f.nowMs = 799L
        f.runDue()
        assertFalse(call.enabled)
        f.nowMs = 800L
        f.fireDue(0)
        assertTrue(call.enabled)
    }

    @Test
    fun unchangedOrIneligibleSwitchDoesNotTouchCanceller() {
        val f = Fixture()
        val call = f.add("a")

        f.switch("a", call, changing = false)
        f.switch("a", call, running = false)
        f.switch("a", call, builtIn = true)

        assertTrue(call.enabled)
        assertTrue(f.timers.isEmpty())
    }

    @Test
    fun alreadyDisabledCancellerIsLeftDisabled() {
        val f = Fixture()
        val call = f.add("a", Call(enabled = false))

        f.switch("a", call)

        assertFalse(call.enabled)
        assertTrue(f.timers.isEmpty())
    }

    @Test
    fun quickSwitchUsesTimeFromLastSwitchButHonorsFirstSwitchCap() {
        val f = Fixture()
        val call = f.add("a")

        f.switch("a", call)
        f.nowMs = 700L
        f.switch("a", call)
        assertEquals(800L, f.timers.last().delayMs)
        f.nowMs = 800L
        f.fireCancelledStale(0)
        assertFalse(call.enabled)
        f.nowMs = 1_500L
        f.fireDue(1)
        assertTrue(call.enabled)

        val capped = Fixture()
        val cappedCall = capped.add("a")
        capped.switch("a", cappedCall)
        capped.nowMs = 700L
        capped.switch("a", cappedCall)
        capped.nowMs = 1_400L
        capped.switch("a", cappedCall)
        capped.nowMs = 2_100L
        capped.switch("a", cappedCall)
        assertEquals(400L, capped.timers.last().delayMs)
        capped.nowMs = 2_500L
        capped.fireDue(capped.timers.lastIndex)
        assertTrue(cappedCall.enabled)
    }

    @Test
    fun headsetLossLandingOnSpeakerStillCountsAsAChange() {
        val f = Fixture()
        val call = f.add("a")

        f.switch("a", call)
        f.nowMs = 500L
        f.switch("a", call)

        assertFalse(call.enabled)
        f.nowMs = 1_300L
        f.fireDue(f.timers.lastIndex)
        assertTrue(call.enabled)
    }

    @Test
    fun callsHaveIndependentBypassWindows() {
        val f = Fixture()
        val first = f.add("one")
        val second = f.add("two")

        f.switch("one", first)
        f.nowMs = 300L
        f.switch("two", second)
        f.nowMs = 800L
        f.fireDue(0)

        assertTrue(first.enabled)
        assertFalse(second.enabled)
        f.nowMs = 1_100L
        f.fireDue(1)
        assertTrue(second.enabled)
    }

    @Test
    fun holdEndAndShutdownCancelPendingRestore() {
        val held = Fixture()
        val heldCall = held.add("a")
        held.switch("a", heldCall)
        held.bypass.onHold("a")
        held.fireCancelledStale(0)
        assertTrue(heldCall.enabled)

        val ended = Fixture()
        val endedCall = ended.add("a")
        ended.switch("a", endedCall)
        ended.bypass.forget("a")
        ended.active.remove("a")
        ended.fireCancelledStale(0)
        assertFalse(endedCall.enabled)

        val shutdown = Fixture()
        val shutdownCall = shutdown.add("a")
        shutdown.switch("a", shutdownCall)
        shutdown.bypass.clear()
        shutdown.fireCancelledStale(0)
        assertFalse(shutdownCall.enabled)
    }

    @Test
    fun staleCallbackCannotAffectReusedKeyOrReplacedGraph() {
        val f = Fixture()
        val oldCall = f.add("a")
        f.switch("a", oldCall)
        val oldTask = f.timers.single().task

        val replacement = f.add("a")
        f.switch("a", replacement)
        assertTrue(f.timers[0].cancelled)
        f.nowMs = 800L
        oldTask.run()
        assertFalse(replacement.enabled)
        f.fireDue(f.timers.lastIndex)
        assertTrue(replacement.enabled)

        val graph = f.add("graph")
        f.switch("graph", graph)
        val graphTimer = f.timers.last().task
        f.active["graph"] = Call()
        f.nowMs = 1_600L
        graphTimer.run()
        assertFalse(graph.enabled)
    }

    @Test
    fun laterSwitchWhileBypassedKeepsCancellerOffUntilLatestRestore() {
        val f = Fixture()
        val call = f.add("a")
        f.switch("a", call)
        val first = f.timers.last().task
        f.nowMs = 600L
        f.switch("a", call)
        val second = f.timers.last().task

        f.fireCancelledStale(0)
        assertFalse(call.enabled)
        f.nowMs = 1_400L
        f.fireDue(f.timers.lastIndex)
        assertTrue(call.enabled)
    }

    @Test
    fun replacementFilterOnSameCallIsBypassedAgainDuringOpenWindow() {
        val f = Fixture()
        val call = f.add("a")
        f.switch("a", call)
        f.nowMs = 600L

        // A stream rebuild can install a fresh, enabled filter before the next route event.
        call.enabled = true
        f.switch("a", call)

        assertFalse(call.enabled)
        f.nowMs = 800L
        f.fireCancelledStale(0)
        assertFalse(call.enabled)
        f.nowMs = 1_400L
        f.fireDue(f.timers.lastIndex)
        assertTrue(call.enabled)
    }

    @Test
    fun failedRestoreRetriesAtOneHundredMillisecondsThenSucceeds() {
        val f = Fixture()
        val call = f.add("a")
        f.switch("a", call)
        f.refusedEnables = 1

        f.nowMs = 800L
        f.fireDue(0)

        assertFalse(call.enabled)
        assertEquals(100L, f.timers.last().delayMs)
        assertEquals(2, f.setterWrites)
        f.nowMs = 900L
        f.fireDue(f.timers.lastIndex)
        assertTrue(call.enabled)
        assertEquals(0, f.failures)
    }

    @Test
    fun permanentRestoreRefusalMakesThreeAttemptsAndReportsFailure() {
        val f = Fixture()
        val call = f.add("a")
        f.switch("a", call)
        f.refusedEnables = 3

        f.nowMs = 800L
        f.fireDue(0)
        f.nowMs = 900L
        f.fireDue(1)
        f.nowMs = 1_000L
        f.fireDue(2)

        assertFalse(call.enabled)
        assertEquals(3, f.timers.size)
        assertEquals(4, f.setterWrites)
        assertEquals(1, f.failures)
    }

    @Test
    fun schedulerRefusalRestoresImmediately() {
        val f = Fixture()
        val call = f.add("a")
        f.acceptSchedules = false

        f.switch("a", call)

        assertTrue(call.enabled)
        assertEquals(0, f.setterWrites)
        assertEquals(0, f.failures)
    }
}
