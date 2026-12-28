package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSwitchEchoBypassTest {
    private class Call(var enabled: Boolean = true)
    private data class Timer(val task: Runnable, val due: Long, val delay: Long, var cancelled: Boolean = false)

    private class Fixture {
        var now = 0L
        var acceptSchedules = true
        var failReads = 0
        var failWrites = 0
        var ignoreWrites = 0
        var ignoredDisables = 0
        var setterWrites = 0
        var failures = 0
        val active = mutableMapOf<String, Call>()
        val timers = mutableListOf<Timer>()
        val bypass = RouteSwitchEchoBypass<Call>(
            now = { now },
            schedule = { task, delay ->
                if (acceptSchedules) timers += Timer(task, now + delay, delay)
                acceptSchedules
            },
            cancel = { task -> timers.filter { it.task === task }.forEach { it.cancelled = true } },
            isCurrent = { key, call -> active[key] === call },
            enabled = { call ->
                if (failReads > 0) {
                    failReads--
                    error("injected enabled read failure")
                }
                call.enabled
            },
            setEnabled = { call, value ->
                setterWrites++
                if (value && failWrites > 0) {
                    failWrites--
                    error("injected enable failure")
                }
                if (!value && ignoredDisables > 0) {
                    ignoredDisables--
                } else if (value && ignoreWrites > 0) {
                    ignoreWrites-- // Model a silent SDK no-op; readback stays false.
                } else {
                    call.enabled = value
                }
            },
            onFailure = { failures++ },
        )

        fun add(key: String, call: Call = Call()) = call.also { active[key] = it }
        fun switch(key: String, call: Call, changing: Boolean = true,
                   from: AudioDeviceKind? = AudioDeviceKind.BLUETOOTH,
                   to: AudioDeviceKind? = AudioDeviceKind.EARPIECE,
                   running: Boolean = true, builtIn: Boolean = false) {
            bypass.beforeChange(key, call, changing, running, builtIn, from, to)
        }
        fun fire(index: Int) {
            assertFalse("cancelled timer", timers[index].cancelled)
            assertTrue("timer fired early", now >= timers[index].due)
            timers[index].task.run()
        }
        fun advanceTo(time: Long) {
            now = time
            fire(timers.lastIndex)
        }
        fun fireCancelled(index: Int) {
            assertTrue(timers[index].cancelled)
            timers[index].task.run()
        }
    }

    @Test
    fun softwareFilterBypassesForAllowedDeviceTransitionsAndRestoresAfterQuietWindow() {
        val kinds = listOf(AudioDeviceKind.BLUETOOTH, AudioDeviceKind.EARPIECE,
            AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES)
        for (from in kinds) for (to in kinds) {
            val f = Fixture()
            val call = f.add("call")
            f.switch("call", call, from = from, to = to)
            assertFalse("$from -> $to", call.enabled)
            assertEquals(800L, f.timers.single().delay)
            f.now = 800L
            f.fire(0)
            assertTrue("$from -> $to", call.enabled)
        }
    }

    @Test
    fun speakerUnknownAndNullTransitionsRestorePendingWindowAndNeverArm() {
        // Includes headset loss landing on speaker (Bluetooth -> Speaker).
        val boundaries = listOf<AudioDeviceKind?>(AudioDeviceKind.SPEAKER, AudioDeviceKind.UNKNOWN, null)
        for (boundary in boundaries) for (asFrom in listOf(true, false)) {
            val pending = Fixture()
            val call = pending.add("call")
            pending.switch("call", call)
            pending.switch("call", call,
                from = if (asFrom) boundary else AudioDeviceKind.BLUETOOTH,
                to = if (asFrom) AudioDeviceKind.EARPIECE else boundary)
            assertTrue("pending $boundary asFrom=$asFrom", call.enabled)
            assertEquals(1, pending.timers.size) // Original timer was cancelled; no new window.
            assertTrue(pending.timers.single().cancelled)

            val idle = Fixture()
            val idleCall = idle.add("call")
            idle.switch("call", idleCall,
                from = if (asFrom) boundary else AudioDeviceKind.BLUETOOTH,
                to = if (asFrom) AudioDeviceKind.EARPIECE else boundary)
            assertTrue(idleCall.enabled)
            assertTrue(idle.timers.isEmpty())
        }
    }

    @Test
    fun speakerNotificationRestoresEveryPendingCall() {
        val f = Fixture()
        val first = f.add("one")
        val second = f.add("two")
        f.switch("one", first)
        f.now = 200L
        f.switch("two", second)

        f.bypass.onSpeaker()

        assertTrue(first.enabled)
        assertTrue(second.enabled)
        assertTrue(f.timers.all { it.cancelled })
    }

    @Test
    fun unchangedEventsDoNotExtendAndQuickSwitchesRespectTheFirstSwitchCap() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.now = 700L
        f.switch("call", call, changing = false)
        assertEquals(1, f.timers.size)
        f.now = 800L
        f.fire(0)
        assertTrue(call.enabled)

        val capped = Fixture()
        val cappedCall = capped.add("call")
        capped.switch("call", cappedCall)
        for (at in listOf(700L, 1_400L, 2_100L)) {
            capped.now = at
            capped.switch("call", cappedCall)
        }
        assertEquals(400L, capped.timers.last().delay)
        capped.now = 2_500L
        capped.fire(capped.timers.lastIndex)
        assertTrue(cappedCall.enabled)
    }

    @Test
    fun onlyRunningSoftwareWithInitiallyEnabledCancellerIsChanged() {
        val f = Fixture()
        val off = f.add("off", Call(enabled = false))
        val running = f.add("running")
        val idle = f.add("idle")
        val builtIn = f.add("built-in")
        f.switch("off", off)
        f.switch("running", running, running = false)
        f.switch("idle", idle, changing = false)
        f.switch("built-in", builtIn, builtIn = true)

        assertFalse(off.enabled)
        assertTrue(running.enabled && idle.enabled && builtIn.enabled)
        assertTrue(f.timers.isEmpty())
        assertEquals(0, f.setterWrites)
    }

    @Test
    fun callsAreIndependentAndReusedKeysRejectCancelledStaleCallbacks() {
        val f = Fixture()
        val first = f.add("one")
        val second = f.add("two")
        f.switch("one", first)
        f.now = 300L
        f.switch("two", second)
        f.now = 800L
        f.fire(0)
        assertTrue(first.enabled)
        assertFalse(second.enabled)

        f.now = 1_100L
        f.fire(1)
        assertTrue(second.enabled)
        f.now = 1_200L
        val old = f.add("reused")
        f.switch("reused", old)
        val stale = f.timers.lastIndex
        val replacement = f.add("reused")
        f.switch("reused", replacement)
        assertTrue(f.timers[stale].cancelled)
        f.fireCancelled(stale)
        assertFalse(replacement.enabled)
    }

    @Test
    fun replacedFilterOnSameCallIsBypassedAgainAndStaleGraphCallbackIsIgnored() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.now = 600L
        call.enabled = true // A rebuilt stream installed a fresh filter on this call.
        f.switch("call", call)
        assertFalse(call.enabled)
        f.now = 800L
        f.fireCancelled(0)
        assertFalse(call.enabled)
        f.now = 1_400L
        f.fire(f.timers.lastIndex)
        assertTrue(call.enabled)

        f.now = 2_000L
        val oldGraph = f.add("graph")
        f.switch("graph", oldGraph)
        val callback = f.timers.lastIndex
        f.add("graph")
        f.now = 2_800L
        f.fire(callback)
        assertFalse(oldGraph.enabled)
    }

    @Test
    fun holdRestoresNowAndEndOrClearIgnoreCancelledCallbacks() {
        val held = Fixture()
        val call = held.add("call")
        held.switch("call", call)
        held.bypass.restoreNow("call")
        assertTrue(call.enabled)
        held.fireCancelled(0)
        assertTrue(call.enabled)

        val ended = Fixture()
        val endedCall = ended.add("call")
        ended.switch("call", endedCall)
        ended.bypass.forget("call")
        ended.active.remove("call")
        ended.fireCancelled(0)
        assertFalse(endedCall.enabled)

        val live = ended.add("next")
        ended.switch("next", live)
        ended.bypass.clear()
        ended.fireCancelled(1)
        assertFalse(live.enabled)
    }

    @Test
    fun scheduleRejectionDoesNotDisableFilterOrLogFailure() {
        val f = Fixture()
        val call = f.add("call")
        f.acceptSchedules = false
        f.switch("call", call)

        assertTrue(call.enabled)
        assertEquals(0, f.setterWrites)
        assertEquals(0, f.failures)
    }

    @Test
    fun silentDisableRetriesBeforeTheMoveAndAbandonsAnUnavailableFilter() {
        val f = Fixture()
        val call = f.add("call")
        f.ignoredDisables = 1
        f.switch("call", call)
        assertFalse("cancellation still on at the device change", call.enabled)
        assertEquals(2, f.setterWrites)
        f.advanceTo(800L)
        assertTrue(call.enabled)

        f.ignoredDisables = 2
        f.switch("call", call)
        assertTrue(call.enabled)
        assertEquals(5, f.setterWrites)
        f.fireCancelled(f.timers.lastIndex)
        assertEquals("no later write to an unrelated filter", 5, f.setterWrites)
    }

    @Test
    fun ignoredRestoreIsDetectedByReadbackAndRetries() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.ignoreWrites = 1
        f.now = 800L
        f.fire(0)
        assertFalse(call.enabled)
        assertEquals(100L, f.timers.last().delay)
        f.now = 900L
        f.fire(f.timers.lastIndex)
        assertTrue(call.enabled)
        assertEquals(0, f.failures)
    }

    @Test
    fun restoreReadOrSetterFailuresRetryTwiceThenContinueEverySecondUntilSuccess() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.failWrites = 3 // Initial attempt and two 100 ms retries.
        f.advanceTo(800L)
        f.advanceTo(900L)
        f.advanceTo(1_000L)
        assertFalse(call.enabled)
        assertEquals(1_000L, f.timers.last().delay)
        assertEquals(1, f.failures)

        f.advanceTo(2_000L)
        assertTrue(call.enabled)
        assertEquals(1, f.failures)
    }

    @Test
    fun failedEnableReadbackRetriesAfterOneHundredMilliseconds() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.failReads = 1
        f.now = 800L
        f.fire(0)
        assertTrue(call.enabled) // Setter worked, but its readback failed.
        assertEquals(100L, f.timers.last().delay)
        f.now = 900L
        f.fire(f.timers.lastIndex)
        assertTrue(call.enabled)
        assertEquals(0, f.failures)
    }

    @Test
    fun terminalTeardownCancelsPersistentRetryWithoutFurtherWrites() {
        val f = Fixture()
        val call = f.add("call")
        f.switch("call", call)
        f.failWrites = 3
        f.advanceTo(800L)
        f.advanceTo(900L)
        f.advanceTo(1_000L)
        val writesAtTeardown = f.setterWrites
        val retry = f.timers.lastIndex

        f.bypass.forget("call")
        f.fireCancelled(retry)

        assertEquals(writesAtTeardown, f.setterWrites)
        assertEquals(1, f.failures)
    }
}
