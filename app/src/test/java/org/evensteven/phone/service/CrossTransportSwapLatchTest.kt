package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #449 verifier caveat: the cellular toggle of a cross-transport swap must be
 * honored when the SIP hold confirms reentrantly inside `setSipHold` (#57),
 * exactly once, and must be canceled by the swap leg's own timeout rollback.
 */
class CrossTransportSwapLatchTest {

    private var toggles = 0
    private val latch = CrossTransportSwapLatch { toggles++ }

    // Reproduces the stall: the engine confirms synchronously inside the hold
    // call, i.e. before `setSipHold` returns. Arming after the call (the old
    // ordering) lost the toggle; arming before drains it exactly once.
    @Test
    fun reentrantConfirmationDuringHoldTogglesCellularExactlyOnce() {
        val accepted = latch.requestHold("sip-1") {
            latch.onHoldConfirmed("sip-1", true)
            true
        }

        assertTrue(accepted)
        assertEquals(1, toggles)
        assertFalse(latch.isWaiting)
    }

    // The normal (asynchronous) route is unchanged: the toggle waits for the
    // signal, then happens once.
    @Test
    fun asynchronousConfirmationTogglesOnlyAfterTheSignal() {
        latch.requestHold("sip-1") { true }
        assertEquals(0, toggles)
        assertTrue(latch.isWaiting)

        latch.onHoldConfirmed("sip-1", true)

        assertEquals(1, toggles)
        assertFalse(latch.isWaiting)
    }

    @Test
    fun repeatedConfirmationNeverTogglesTwice() {
        latch.requestHold("sip-1") { true }

        latch.onHoldConfirmed("sip-1", true)
        latch.onHoldConfirmed("sip-1", true)
        latch.onHoldConfirmed("sip-1", true)

        assertEquals(1, toggles)
    }

    // Timeout rollback: the swap is canceled and the cellular leg is untouched.
    @Test
    fun timeoutRollbackCancelsSwapAndNeverToggles() {
        latch.requestHold("sip-1") { true }

        latch.onHoldExpired("sip-1")
        assertFalse(latch.isWaiting)
        latch.onHoldConfirmed("sip-1", true)

        assertEquals(0, toggles)
    }

    // Secondary caveat: an unrelated hold expiry must not disarm the swap.
    @Test
    fun unrelatedHoldExpiryKeepsSwapArmed() {
        latch.requestHold("sip-1") { true }

        latch.onHoldExpired("sip-2")
        assertTrue(latch.isWaiting)

        latch.onHoldConfirmed("sip-1", true)
        assertEquals(1, toggles)
    }

    // A confirmed resume aborts the swap without flipping the cellular leg.
    @Test
    fun resumeConfirmationAbortsWithoutToggling() {
        latch.requestHold("sip-1") { true }

        latch.onHoldConfirmed("sip-1", false)

        assertEquals(0, toggles)
        assertFalse(latch.isWaiting)
    }

    // A refused hold leaves nothing armed, so a later stale signal is inert.
    @Test
    fun refusedHoldLeavesNothingArmed() {
        assertFalse(latch.requestHold("sip-1") { false })
        assertFalse(latch.isWaiting)

        latch.onHoldConfirmed("sip-1", true)
        assertEquals(0, toggles)
    }

    @Test
    fun callEndCancelsOnlyTheMatchingSwap() {
        latch.requestHold("sip-1") { true }

        latch.onCallEnded("sip-2")
        assertTrue(latch.isWaiting)

        latch.onCallEnded("sip-1")
        assertFalse(latch.isWaiting)
        latch.onHoldConfirmed("sip-1", true)
        assertEquals(0, toggles)
    }

    // End-to-end of the two units the coordinator wires together: the reentrant
    // signal is buffered by PendingHoldRequests and resolved as
    // ConfirmedWhileInFlight, which then drains the latch.
    @Test
    fun pendingHoldReentrantOutcomeDrainsLatch() {
        val holds = PendingHoldRequests { 1_000L }
        val issue = holds.begin(
            "sip-1",
            hold = true,
            baseline = HoldBaseline(localHold = false, remoteHold = false, phase = CallPhase.ACTIVE)
        )

        var outcome: HoldOutcome? = null
        val accepted = latch.requestHold("sip-1") {
            // Engine callback while setHold is in flight: buffered, not published.
            assertEquals(HoldSignalResult.Dropped, holds.onLocalSignal("sip-1", true))
            outcome = holds.onEngineResult(issue, true)
            // Mirrors runHoldIssue: a reentrant outcome drains the latch.
            val confirmed = outcome as? HoldOutcome.ConfirmedWhileInFlight
            if (confirmed != null) latch.onHoldConfirmed("sip-1", confirmed.hold)
            confirmed != null
        }

        assertTrue(accepted)
        assertEquals(HoldOutcome.ConfirmedWhileInFlight(true), outcome)
        assertEquals(1, toggles)
        assertFalse(latch.isWaiting)
    }
}
