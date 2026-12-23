package org.evensteven.phone.service.nemotron

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fallback rules of [NpuFallbackPolicy] (#834): every trigger, one-way, both sides together. */
class NpuFallbackPolicyTest {

    private val clock = longArrayOf(1_000L)
    private val policy = NpuFallbackPolicy { clock[0] }

    private fun advance(ms: Long) {
        clock[0] += ms
    }

    private fun readyNpu(): NpuFallbackPolicy {
        assertTrue(policy.beginProbe())
        assertTrue(policy.markNpuReady())
        return policy
    }

    @Test
    fun bindOverFiveSecondsFallsBackToCpu() {
        assertTrue(policy.beginProbe())
        advance(NpuFallbackPolicy.BIND_TIMEOUT_MS)
        assertFalse(policy.checkTimeouts()) // over 5 s means strictly more
        advance(1)
        assertTrue(policy.checkTimeouts())
        assertEquals(NpuFallbackPolicy.State.CPU, policy.state)
        assertEquals(NpuFallbackPolicy.Reason.BIND_TIMEOUT, policy.fallbackReason)
    }

    @Test
    fun readyInsideTheBudgetClearsTheBindTimer() {
        assertTrue(policy.beginProbe())
        advance(4_000)
        assertTrue(policy.markNpuReady())
        advance(60_000)
        assertFalse(policy.checkTimeouts())
        assertEquals(NpuFallbackPolicy.State.NPU, policy.state)
    }

    @Test
    fun serviceLostBinderDiedAndDeadPeerAllFallBackOnce() {
        var p = readyNpu()
        assertTrue(p.onServiceLost())
        assertEquals(NpuFallbackPolicy.Reason.SERVICE_LOST, p.fallbackReason)
        assertFalse(p.onServiceLost())

        clock[0] = 1_000L
        p = NpuFallbackPolicy { clock[0] }.also { it.beginProbe(); it.markNpuReady() }
        assertTrue(p.onBinderDead())
        assertEquals(NpuFallbackPolicy.Reason.SERVICE_LOST, p.fallbackReason)
        assertEquals(NpuFallbackPolicy.State.CPU, p.state)
    }

    @Test
    fun anErrorEventFallsBackAndTheFirstReasonSticks() {
        readyNpu()
        assertTrue(policy.onErrorEvent())
        assertEquals(NpuFallbackPolicy.Reason.ERROR_EVENT, policy.fallbackReason)
        assertFalse(policy.onServiceLost())
        assertFalse(policy.onLoad(9.0))
        assertEquals(NpuFallbackPolicy.Reason.ERROR_EVENT, policy.fallbackReason)
    }

    @Test
    fun noAnswerForFiveSecondsWhileAudioWaitsFallsBack() {
        readyNpu()
        advance(60_000)
        assertFalse(policy.checkTimeouts()) // nothing waiting: silence is not an outage
        policy.noteAudioWaiting(true)
        advance(NpuFallbackPolicy.NO_ANSWER_MS - 1)
        assertFalse(policy.checkTimeouts())
        advance(1)
        assertTrue(policy.checkTimeouts())
        assertEquals(NpuFallbackPolicy.Reason.NO_ANSWER, policy.fallbackReason)
    }

    @Test
    fun progressRestartsTheNoAnswerWait() {
        readyNpu()
        policy.noteAudioWaiting(true)
        advance(4_000)
        policy.noteProgress()
        policy.noteAudioWaiting(true)
        advance(4_999)
        assertFalse(policy.checkTimeouts())
        advance(1)
        assertTrue(policy.checkTimeouts())
    }

    @Test
    fun loadAboveOneForTenSecondsFallsBack() {
        readyNpu()
        assertFalse(policy.onLoad(1.2))
        advance(NpuFallbackPolicy.LOAD_SUSTAIN_MS - 1)
        assertFalse(policy.onLoad(1.2))
        advance(1)
        assertTrue(policy.onLoad(1.2))
        assertEquals(NpuFallbackPolicy.Reason.LOAD_HIGH, policy.fallbackReason)
    }

    @Test
    fun aLoadDipRestartsTheTenSecondsAndExactlyOneIsNotAbove() {
        readyNpu()
        assertFalse(policy.onLoad(1.5))
        advance(5_000)
        assertFalse(policy.onLoad(1.0))
        assertFalse(policy.onLoad(1.5))
        advance(NpuFallbackPolicy.LOAD_SUSTAIN_MS - 1)
        assertFalse(policy.onLoad(1.5))
        advance(1)
        assertTrue(policy.onLoad(1.5))
    }

    @Test
    fun thereIsNoWayBackToTheNpu() {
        readyNpu()
        assertTrue(policy.onErrorEvent())
        assertFalse(policy.beginProbe())
        assertFalse(policy.markNpuReady())
        assertFalse(policy.chooseCpu())
        assertEquals(NpuFallbackPolicy.State.CPU, policy.state)
    }

    @Test
    fun choosingCpuFirstIsTerminalAndKeepsNoReason() {
        assertTrue(policy.chooseCpu())
        assertFalse(policy.beginProbe())
        assertFalse(policy.markNpuReady())
        assertNull(policy.fallbackReason)
        assertFalse(policy.acceptsNpuEvents())
    }

    @Test
    fun oneSwitchMovesBothSidesTogether() {
        // One policy per call, shared by both sides: neither side can stay behind.
        readyNpu()
        val near = Side(policy)
        val far = Side(policy)
        assertTrue(near.accepts() && far.accepts())
        assertTrue(policy.onServiceLost())
        assertFalse(near.accepts())
        assertFalse(far.accepts())
    }

    /** Stand-in for one call side reading the shared policy. */
    private class Side(private val policy: NpuFallbackPolicy) {
        fun accepts(): Boolean = policy.acceptsNpuEvents()
    }

    @Test
    fun closeDuringBindIgnoresEveryLaterTrigger() {
        assertTrue(policy.beginProbe())
        policy.close()
        advance(60_000)
        assertFalse(policy.checkTimeouts())
        assertFalse(policy.onServiceLost())
        assertFalse(policy.onErrorEvent())
        assertFalse(policy.markNpuReady())
        assertEquals(NpuFallbackPolicy.State.CLOSED, policy.state)
        assertFalse(policy.acceptsNpuEvents())
    }

    @Test
    fun closeWhileRunningStopsEventsWithoutAFallback() {
        readyNpu()
        policy.close()
        assertFalse(policy.onErrorEvent())
        assertFalse(policy.checkTimeouts())
        assertEquals(NpuFallbackPolicy.State.CLOSED, policy.state)
        assertNull(policy.fallbackReason)
    }

    @Test
    fun lateEventsAfterTheSwitchAreIgnored() {
        readyNpu()
        policy.noteAudioWaiting(true)
        assertFalse(policy.onLoad(1.0)) // exactly 1.0: no switch yet
        assertFalse(policy.onLoad(2.0))
        advance(NpuFallbackPolicy.LOAD_SUSTAIN_MS)
        assertTrue(policy.onLoad(2.0))
        assertFalse(policy.acceptsNpuEvents())
        assertFalse(policy.onErrorEvent())
        assertFalse(policy.onServiceLost())
        assertFalse(policy.checkTimeouts())
        assertFalse(policy.markNpuReady())
        assertEquals(NpuFallbackPolicy.Reason.LOAD_HIGH, policy.fallbackReason)
    }

    @Test
    fun audioWaitingNotedWhileProbingDoesNotStartTheNoAnswerTimer() {
        assertTrue(policy.beginProbe())
        advance(60_000)
        policy.noteAudioWaiting(true) // too early: no timer may start here
        assertTrue(policy.markNpuReady())
        advance(NpuFallbackPolicy.NO_ANSWER_MS + 1_000)
        assertFalse(policy.checkTimeouts())
        assertEquals(NpuFallbackPolicy.State.NPU, policy.state)
    }

    @Test
    fun lateProgressAfterTheSwitchDoesNotResurrectAnything() {
        readyNpu()
        assertTrue(policy.onErrorEvent())
        policy.noteProgress()
        policy.noteAudioWaiting(true)
        advance(120_000)
        assertFalse(policy.checkTimeouts())
        assertFalse(policy.acceptsNpuEvents())
        assertEquals(NpuFallbackPolicy.State.CPU, policy.state)
        assertEquals(NpuFallbackPolicy.Reason.ERROR_EVENT, policy.fallbackReason)
    }
}
