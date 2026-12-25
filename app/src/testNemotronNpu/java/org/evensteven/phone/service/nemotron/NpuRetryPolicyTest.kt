package org.evensteven.phone.service.nemotron

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retry-once rules of [NpuRetryPolicy] (#834): no fallback, both sides together, one instance per call. */
class NpuRetryPolicyTest {

    private val clock = longArrayOf(1_000L)
    private val policy = NpuRetryPolicy { clock[0] }

    private fun advance(ms: Long) {
        clock[0] += ms
    }

    private fun readyNpu(p: NpuRetryPolicy = policy): NpuRetryPolicy {
        assertTrue(p.beginProbe())
        assertTrue(p.markReady())
        return p
    }

    private fun freshReady(): NpuRetryPolicy {
        clock[0] = 1_000L
        return readyNpu(NpuRetryPolicy { clock[0] })
    }

    @Test
    fun probeLoadOverFifteenSecondsRetriesOnceThenGivesUp() {
        assertTrue(policy.beginProbe())
        advance(NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts()) // over means strictly more
        advance(1)
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.State.PROBING, policy.state)
        assertEquals(2, policy.attempt)
        assertEquals(NpuRetryPolicy.Reason.PROBE_TIMEOUT, policy.failureReason)
        assertFalse(policy.acceptsEvents())
        // The retry attempt gets its own full load budget.
        advance(NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS + 1)
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.State.DEAD, policy.state)
    }

    @Test
    fun readyInsideTheBudgetClearsTheProbeTimer() {
        assertTrue(policy.beginProbe())
        advance(14_000)
        assertTrue(policy.markReady())
        advance(60_000)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.State.READY, policy.state)
        assertTrue(policy.acceptsEvents())
    }

    @Test
    fun binderDeathRetriesOnceThenGivesUp() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
        assertEquals(NpuRetryPolicy.Reason.BINDER_DEATH, policy.failureReason)
        assertEquals(NpuRetryPolicy.State.PROBING, policy.state)
        assertTrue(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onBinderDeath())
        assertEquals(NpuRetryPolicy.State.DEAD, policy.state)
        assertFalse(policy.acceptsEvents())
    }

    @Test
    fun errorEventRetriesOnceAndSecondFailureGivesUp() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onErrorEvent())
        assertTrue(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onErrorEvent())
        assertEquals(NpuRetryPolicy.Reason.ERROR_EVENT, policy.failureReason)
    }

    @Test
    fun aFailedProbeRetriesOnceThenGivesUp() {
        assertTrue(policy.beginProbe())
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onProbeFailed())
        assertEquals(2, policy.attempt)
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onProbeFailed())
        assertEquals(NpuRetryPolicy.State.DEAD, policy.state)
    }

    @Test
    fun noAnswerForFiveSecondsWhileAudioWaitsRetriesOnce() {
        readyNpu()
        advance(60_000)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts()) // nothing waiting: silence is not an outage
        policy.noteAudioWaiting(true)
        advance(NpuRetryPolicy.NO_ANSWER_MS - 1)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        advance(1)
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.Reason.NO_ANSWER, policy.failureReason)
        assertTrue(policy.markReady())
        policy.noteAudioWaiting(true)
        advance(NpuRetryPolicy.NO_ANSWER_MS)
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.checkTimeouts())
    }

    @Test
    fun progressRestartsTheNoAnswerWait() {
        readyNpu()
        policy.noteAudioWaiting(true)
        advance(4_000)
        policy.noteProgress()
        policy.noteAudioWaiting(true)
        advance(4_999)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        advance(1)
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.checkTimeouts())
    }

    @Test
    fun loadAboveOneForFifteenSecondsRetriesOnce() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.2))
        advance(NpuRetryPolicy.LOAD_SUSTAIN_MS - 1)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.2))
        advance(1)
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onLoad(1.2))
        assertEquals(NpuRetryPolicy.Reason.LOAD_HIGH, policy.failureReason)
        assertTrue(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.2))
        advance(NpuRetryPolicy.LOAD_SUSTAIN_MS)
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onLoad(1.2))
    }

    @Test
    fun aLoadDipRestartsTheFifteenSecondsAndExactlyOneIsNotAbove() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.5))
        advance(5_000)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.0))
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.5))
        advance(NpuRetryPolicy.LOAD_SUSTAIN_MS - 1)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(1.5))
        advance(1)
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onLoad(1.5))
    }

    @Test
    fun retryOnceMovesBothSidesTogether() {
        // One policy per call, shared by both sides: neither side can stay behind.
        readyNpu()
        val near = Side(policy)
        val far = Side(policy)
        assertTrue(near.accepts() && far.accepts())
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
        assertFalse(near.accepts())
        assertFalse(far.accepts())
        assertTrue(policy.markReady())
        assertTrue(near.accepts() && far.accepts())
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onBinderDeath())
        assertFalse(near.accepts())
        assertFalse(far.accepts())
    }

    /** Stand-in for one call side reading the shared policy. */
    private class Side(private val policy: NpuRetryPolicy) {
        fun accepts(): Boolean = policy.acceptsEvents()
    }

    @Test
    fun closeDuringBindIgnoresLateReadyAndEveryLaterTrigger() {
        assertTrue(policy.beginProbe())
        policy.close()
        assertFalse(policy.markReady())
        advance(60_000)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onBinderDeath())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onErrorEvent())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onProbeFailed())
        assertEquals(NpuRetryPolicy.State.CLOSED, policy.state)
        assertFalse(policy.acceptsEvents())
        assertFalse(policy.beginProbe())
    }

    @Test
    fun closeWhileRunningStopsEventsWithoutAFailure() {
        readyNpu()
        policy.close()
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onErrorEvent())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.State.CLOSED, policy.state)
        assertNull(policy.failureReason)
    }

    @Test
    fun lateEventsAfterGiveUpAreIgnored() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
        assertTrue(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.GIVE_UP, policy.onErrorEvent())
        policy.noteProgress()
        policy.noteAudioWaiting(true)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onLoad(9.0))
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onBinderDeath())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onErrorEvent())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        assertFalse(policy.markReady())
        assertFalse(policy.beginProbe())
        assertEquals(NpuRetryPolicy.Reason.ERROR_EVENT, policy.failureReason)
        assertEquals(NpuRetryPolicy.State.DEAD, policy.state)
    }

    @Test
    fun lateProgressAfterRetryDecisionDoesNotResurrectTheFirstAttempt() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onErrorEvent())
        // Progress during the retry probe is the new attempt's, not a resurrection.
        policy.noteProgress()
        assertEquals(NpuRetryPolicy.State.PROBING, policy.state)
        assertFalse(policy.acceptsEvents())
        assertTrue(policy.markReady())
        assertTrue(policy.acceptsEvents())
    }

    @Test
    fun newCallWithinTheIdleReleaseGetsAFreshRetryBudget() {
        readyNpu()
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
        assertTrue(policy.markReady())
        policy.close()
        advance(NpuRetryPolicy.IDLE_RELEASE_MS - 1)
        assertTrue(policy.withinIdleRelease())
        advance(1)
        assertFalse(policy.withinIdleRelease())
        assertTrue(policy.resetForNewCall())
        assertEquals(0, policy.attempt)
        assertFalse(policy.retryUsed)
        assertNull(policy.failureReason)
        assertTrue(policy.beginProbe())
        assertTrue(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.RETRY, policy.onBinderDeath())
    }

    @Test
    fun audioWaitingNotedWhileProbingDoesNotStartTheNoAnswerTimer() {
        assertTrue(policy.beginProbe())
        advance(60_000)
        policy.noteAudioWaiting(true) // too early: no timer may start here
        assertTrue(policy.markReady())
        advance(NpuRetryPolicy.NO_ANSWER_MS + 1_000)
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.checkTimeouts())
        assertEquals(NpuRetryPolicy.State.READY, policy.state)
    }

    @Test
    fun beginAndReadyAreSingleAttemptTransitions() {
        assertFalse(policy.markReady())
        assertEquals(NpuRetryPolicy.Decision.NONE, policy.onBinderDeath())
        assertTrue(policy.beginProbe())
        assertFalse(policy.beginProbe())
        assertTrue(policy.markReady())
        assertFalse(policy.markReady())
        assertFalse(policy.beginProbe())
        assertEquals(1, policy.attempt)
    }

    @Test
    fun freshInstancesStartUndecidedForEachTriggerKind() {
        var p = freshReady()
        assertEquals(NpuRetryPolicy.Decision.RETRY, p.onBinderDeath())

        p = freshReady()
        assertEquals(NpuRetryPolicy.Decision.RETRY, p.onErrorEvent())

        p = freshReady()
        p.noteAudioWaiting(true)
        advance(NpuRetryPolicy.NO_ANSWER_MS)
        assertEquals(NpuRetryPolicy.Decision.RETRY, p.checkTimeouts())
    }
}
