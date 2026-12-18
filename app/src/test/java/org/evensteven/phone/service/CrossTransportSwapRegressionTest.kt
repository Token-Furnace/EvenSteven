package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.service.UnifiedCallActionPlanner.CrossTransportSwapPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #449: cross-transport (cellular <-> SIP) swap sequencing and auto-resume.
 *
 * These pin the pure decisions used by UnifiedCallCoordinator:
 *  - never touch the second leg before the first leg's hold is confirmed;
 *  - a failed/unconfirmed hold leaves the other leg untouched;
 *  - ending the active leg resumes the held leg on the other transport.
 */
class CrossTransportSwapRegressionTest {

    // ------------------------------------------------ SIP primary -> cell secondary

    @Test
    fun sipPrimary_active_startsByHoldingSip() {
        assertEquals(
            CrossTransportSwapPolicy.Step.HOLD_SIP_FIRST,
            CrossTransportSwapPolicy.sipPrimaryStep(sipIsOnHold = false, sipHoldPending = false)
        )
    }

    @Test
    fun sipPrimary_alreadyHeld_togglesCellularImmediately() {
        assertEquals(
            CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR,
            CrossTransportSwapPolicy.sipPrimaryStep(sipIsOnHold = true, sipHoldPending = false)
        )
    }

    @Test
    fun sipPrimary_holdPending_doesNotIssueASecondHold() {
        assertEquals(
            CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR,
            CrossTransportSwapPolicy.sipPrimaryStep(sipIsOnHold = false, sipHoldPending = true)
        )
    }

    @Test
    fun afterSipHoldSignal_onlyConfirmationTogglesCellular() {
        assertEquals(
            CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR,
            CrossTransportSwapPolicy.afterSipHoldSignal(holdConfirmed = true)
        )
        assertEquals(
            CrossTransportSwapPolicy.Step.ABORT,
            CrossTransportSwapPolicy.afterSipHoldSignal(holdConfirmed = false)
        )
    }

    // ------------------------------------------------ Cell primary -> SIP secondary

    @Test
    fun cellPrimary_active_waitsForTelecomHold() {
        assertEquals(
            CrossTransportSwapPolicy.Step.WAIT_CELLULAR_HOLD,
            CrossTransportSwapPolicy.cellularPrimaryStep(CallPhase.ACTIVE)
        )
        assertEquals(
            CrossTransportSwapPolicy.Step.WAIT_CELLULAR_HOLD,
            CrossTransportSwapPolicy.cellularPrimaryStep(null)
        )
    }

    @Test
    fun cellPrimary_onHold_resumesSip() {
        assertEquals(
            CrossTransportSwapPolicy.Step.RESUME_SIP,
            CrossTransportSwapPolicy.cellularPrimaryStep(CallPhase.ON_HOLD)
        )
    }

    // ------------------------------------------------ auto-resume on leg end

    @Test
    fun cellularEnded_resumesOnlyHeldSip() {
        assertTrue(
            CrossTransportSwapPolicy.resumeSipAfterCellularEnd(
                cellularEnded = true,
                sipIsOnHold = true
            )
        )
        assertFalse(
            CrossTransportSwapPolicy.resumeSipAfterCellularEnd(
                cellularEnded = true,
                sipIsOnHold = false
            )
        )
        assertFalse(
            CrossTransportSwapPolicy.resumeSipAfterCellularEnd(
                cellularEnded = false,
                sipIsOnHold = true
            )
        )
    }

    @Test
    fun sipEnded_resumesOnlyHeldCellular() {
        assertTrue(
            CrossTransportSwapPolicy.resumeCellularAfterSipEnd(
                sipEnded = true,
                cellularPhase = CallPhase.ON_HOLD
            )
        )
        assertFalse(
            CrossTransportSwapPolicy.resumeCellularAfterSipEnd(
                sipEnded = true,
                cellularPhase = CallPhase.ACTIVE
            )
        )
        assertFalse(
            CrossTransportSwapPolicy.resumeCellularAfterSipEnd(
                sipEnded = false,
                cellularPhase = CallPhase.ON_HOLD
            )
        )
    }
}
