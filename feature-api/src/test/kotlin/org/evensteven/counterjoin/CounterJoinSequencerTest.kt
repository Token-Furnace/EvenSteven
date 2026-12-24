package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sequencing state machine tests for [CounterJoinSequencer] (tracking #747,
 * spec lines 10-12): pieces in order one at a time, next only after the
 * previous got its final SIP answer, spacing S between final answer of piece k
 * and send of piece k+1, stop on refused/unanswered/FAILED with "k of m sent"
 * accounting, retry resends the WHOLE message (new run), never single pieces,
 * never automatic; UNKNOWN is treated as unanswered (fail-closed), never a
 * verbatim resend.
 *
 * Pure logic tests: the injected clock is a fake advanced by the test; S and
 * the unanswered window come from [CounterJoinPaceConfig] (provisional).
 * JUnit4 creates a fresh test instance (and sequencer) per test method.
 */
class CounterJoinSequencerTest {

    private var nowMs = 0L
    private val sequencer = CounterJoinSequencer { nowMs }

    private val spacingMs: Long get() = CounterJoinPaceConfig.spacingMs

    private fun advancePastSpacing() {
        nowMs += spacingMs
    }

    // ------------------------------------------------------------------ begin

    @Test
    fun beginReturnsSendFirstImmediately() {
        val step = sequencer.begin(listOf("a", "b", "c"))
        assertEquals(CounterJoinSequencer.Step.SendNext(pieceIndex = 1, delayMs = 0), step)
        assertEquals(0 to 3, sequencer.stoppedKOfM())
        assertFalse(sequencer.isComplete())
    }

    @Test
    fun beginWithNoPiecesStaysIdle() {
        // A zero-piece run has no piece 1 to send; fail closed with Idle.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.begin(emptyList()))
        assertEquals(0 to 0, sequencer.stoppedKOfM())
    }

    @Test
    fun beginRefusedStopsAtZero() {
        // Refused-before-start (e.g. over-cap plan refusal, reason owned by the
        // split seam): nothing was sent.
        val step = sequencer.beginRefused()
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 0, CounterJoinSequencer.StopReason.EngineRefused),
            step,
        )
        assertEquals(0 to 0, sequencer.stoppedKOfM())
    }

    // ------------------------------------------------- next piece only after
    // ------------------------------------------------- the final answer

    @Test
    fun nextPieceOnlyAfterFinalAnswer() {
        sequencer.begin(listOf("a", "b", "c"))
        val awaited = sequencer.pieceDispatched(1, "m1")
        assertEquals(CounterJoinSequencer.Step.AwaitFinalAnswer("m1", 1), awaited)

        // Non-terminal statuses must NOT release the next piece (wiring still
        // updates its repo with them; sequencing ignores them).
        for (status in listOf(CjStatus.QUEUED, CjStatus.SENDING, CjStatus.RECEIVED)) {
            val step = sequencer.onStatus("m1", status, "")
            assertEquals("status $status must not advance the run", CounterJoinSequencer.Step.Idle, step)
        }
        // The run is still awaiting m1: its FAILED answer stops it.
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 3, CounterJoinSequencer.StopReason.PieceFailed),
            sequencer.onStatus("m1", CjStatus.FAILED, "boom"),
        )
    }

    @Test
    fun unknownMessageIdIsIgnored() {
        sequencer.begin(listOf("a", "b"))
        sequencer.pieceDispatched(1, "m1")
        // Statuses/timeouts for message ids that are not the awaited one are ignored.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.onStatus("stale", CjStatus.SENT, ""))
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.onStatus("stale", CjStatus.FAILED, "x"))
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.unansweredTimeout("stale"))
        // Run untouched: m1's own final answer still works (check DISAGREE fix:
        // success with pieces left returns SendNext(k+1, spacingMs) directly).
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = spacingMs),
            sequencer.onStatus("m1", CjStatus.DELIVERED, ""),
        )
        advancePastSpacing()
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = 0),
            sequencer.spacingElapsed(),
        )
    }

    // ------------------------------------------------------------- spacing S

    @Test
    fun spacingIsConfiguredDelayBetweenPieces() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        // Final answer of piece 1: SendNext(k+1, spacingMs) directly (check
        // DISAGREE fix: delayMs == spacingMs on the onStatus step).
        val answered = sequencer.onStatus("m1", CjStatus.SENT, "")
        assertEquals(CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = spacingMs), answered)
        assertEquals(spacingMs, (answered as CounterJoinSequencer.Step.SendNext).delayMs)
        assertEquals(1 to 3, sequencer.stoppedKOfM())

        // Early spacingElapsed (S not elapsed on the injected clock): no advance.
        nowMs += spacingMs - 1
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.spacingElapsed())

        // After S the wiring timer fires spacingElapsed: release now, delay 0.
        nowMs += 1
        val next = sequencer.spacingElapsed()
        assertEquals(CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = 0), next)
        assertEquals(0, (next as CounterJoinSequencer.Step.SendNext).delayMs)
    }

    @Test
    fun spacingElapsedIssuesOnceAndStopsAdvancingAfterDispatch() {
        sequencer.begin(listOf("a", "b"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        advancePastSpacing()
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = 0),
            sequencer.spacingElapsed(),
        )
        // Second spacingElapsed: the SendNext was already issued, no repeat.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.spacingElapsed())
        // Once piece 2 is dispatched the spacing phase is over.
        sequencer.pieceDispatched(2, "m2")
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.spacingElapsed())
    }

    // ---------------------------------------------------------------- stops

    @Test
    fun engineRefusedFirstPieceStopsAtZeroOfM() {
        sequencer.begin(listOf("a", "b", "c"))
        val step = sequencer.engineRefusedPiece(1)
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 3, CounterJoinSequencer.StopReason.EngineRefused),
            step,
        )
        assertEquals(0 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun engineRefusedLaterPieceCountsOnlySuccessfulAnswers() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        // Engine returns null for piece 2: piece 2 never got a final answer.
        val step = sequencer.engineRefusedPiece(2)
        assertEquals(
            CounterJoinSequencer.Step.Stopped(1, 3, CounterJoinSequencer.StopReason.EngineRefused),
            step,
        )
        assertEquals(1 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun pacerRefusedBeforeFirstPieceStopsAtZeroOfM() {
        sequencer.begin(listOf("a", "b", "c"))
        // Wiring's pacer check refuses before piece 1 is sent: piece 1 not sent.
        val step = sequencer.pacerRefused(0)
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 3, CounterJoinSequencer.StopReason.PacerRefused),
            step,
        )
        assertEquals(0 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun pacerRefusedBeforeNextPieceKeepsSuccessfulCount() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        // Pacer refuses the budget for piece 2 before it is sent.
        val step = sequencer.pacerRefused(1)
        assertEquals(
            CounterJoinSequencer.Step.Stopped(1, 3, CounterJoinSequencer.StopReason.PacerRefused),
            step,
        )
        assertEquals(1 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun unansweredTimeoutStopsRun() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        val step = sequencer.unansweredTimeout("m1")
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 3, CounterJoinSequencer.StopReason.Unanswered),
            step,
        )
        assertEquals(0 to 3, sequencer.stoppedKOfM())
        // The run is terminal: a repeated/stale timeout changes nothing.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.unansweredTimeout("m1"))
    }

    @Test
    fun unansweredTimeoutAfterFinalAnswerIsIgnored() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        // Stale timer for an already-answered piece must not stop a healthy run.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.unansweredTimeout("m1"))
        advancePastSpacing()
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = 0),
            sequencer.spacingElapsed(),
        )
    }

    @Test
    fun failedPieceStopsRunAndIsNotCounted() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(2, "m2")
        val step = sequencer.onStatus("m2", CjStatus.FAILED, "486")
        assertEquals(
            CounterJoinSequencer.Step.Stopped(1, 3, CounterJoinSequencer.StopReason.PieceFailed),
            step,
        )
        // k counts pieces that got a successful final answer only; the FAILED
        // piece (2) is not counted.
        assertEquals(1 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun unknownStatusStopsAsUnansweredAndNeverResendsVerbatim() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(2, "m2")
        // UNKNOWN is fail-closed (VoipMessageStatus comment): treated as
        // unanswered/stopped, never as a verbatim resend trigger.
        val step = sequencer.onStatus("m2", CjStatus.UNKNOWN, "")
        assertEquals(
            CounterJoinSequencer.Step.Stopped(1, 3, CounterJoinSequencer.StopReason.Unanswered),
            step,
        )
        assertEquals(1 to 3, sequencer.stoppedKOfM())
        // No verbatim resend: single-piece retry is refused, only a whole-message
        // user retry can send again.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.singlePieceRetryRequest(2))
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 1, delayMs = 0),
            sequencer.retryWholeMessage(),
        )
    }

    // ------------------------------------------------------------- completion

    @Test
    fun allPiecesSentCompletesRun() {
        sequencer.begin(listOf("a", "b"))
        sequencer.pieceDispatched(1, "m1")
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = spacingMs),
            sequencer.onStatus("m1", CjStatus.SENT, ""),
        )
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(2, "m2")
        // Last piece answered successfully: run completes, no stop step.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.onStatus("m2", CjStatus.DELIVERED, ""))
        assertTrue(sequencer.isComplete())
        assertEquals(2 to 2, sequencer.stoppedKOfM())
        // Terminal: nothing advances afterwards, no next piece.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.spacingElapsed())
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.onStatus("m2", CjStatus.SENT, ""))
    }

    // ----------------------------------------------------------------- retry

    @Test
    fun retryWholeMessageResendsAllPiecesAsNewRun() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(2, "m2")
        sequencer.onStatus("m2", CjStatus.FAILED, "boom")

        // User-initiated retry: NEW run, all pieces again, state reset.
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 1, delayMs = 0),
            sequencer.retryWholeMessage(),
        )
        assertEquals(0 to 3, sequencer.stoppedKOfM())
        assertFalse(sequencer.isComplete())

        // The new run completes the whole message again.
        sequencer.pieceDispatched(1, "n1")
        sequencer.onStatus("n1", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(2, "n2")
        sequencer.onStatus("n2", CjStatus.SENT, "")
        advancePastSpacing()
        sequencer.spacingElapsed()
        sequencer.pieceDispatched(3, "n3")
        sequencer.onStatus("n3", CjStatus.DELIVERED, "")
        assertTrue(sequencer.isComplete())
        assertEquals(3 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun retryMidRunIsIgnoredSoNothingDoubleSends() {
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        // A piece is in flight: a user retry must not start a parallel run.
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.retryWholeMessage())
        // Run untouched: m1 is still the awaited piece.
        assertEquals(
            CounterJoinSequencer.Step.Stopped(0, 3, CounterJoinSequencer.StopReason.PieceFailed),
            sequencer.onStatus("m1", CjStatus.FAILED, "boom"),
        )
    }

    @Test
    fun singlePieceRetryIsNeverPerformed() {
        // Mid-run: refused, run continues untouched.
        sequencer.begin(listOf("a", "b", "c"))
        sequencer.pieceDispatched(1, "m1")
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.singlePieceRetryRequest(1))
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = spacingMs),
            sequencer.onStatus("m1", CjStatus.SENT, ""),
        )
        advancePastSpacing()
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 2, delayMs = 0),
            sequencer.spacingElapsed(),
        )
        // After a stop: refused, accounting unchanged, no send.
        sequencer.pieceDispatched(2, "m2")
        sequencer.onStatus("m2", CjStatus.FAILED, "boom")
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.singlePieceRetryRequest(2))
        assertEquals(1 to 3, sequencer.stoppedKOfM())
    }

    @Test
    fun stoppedRunNeverSendsAnythingByItself() {
        sequencer.begin(listOf("a", "b"))
        sequencer.pieceDispatched(1, "m1")
        sequencer.onStatus("m1", CjStatus.UNKNOWN, "")
        // After the stop no method other than the user-initiated whole-message
        // retry produces a SendNext (no automatic retry, timers only spacing).
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.onStatus("m1", CjStatus.SENT, ""))
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.unansweredTimeout("m1"))
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.spacingElapsed())
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.singlePieceRetryRequest(1))
        assertEquals(CounterJoinSequencer.Step.Idle, sequencer.pieceDispatched(2, "m9"))
        assertEquals(0 to 2, sequencer.stoppedKOfM())
        assertEquals(
            CounterJoinSequencer.Step.SendNext(pieceIndex = 1, delayMs = 0),
            sequencer.retryWholeMessage(),
        )
    }
}
