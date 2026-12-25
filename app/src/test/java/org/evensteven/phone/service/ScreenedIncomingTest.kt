package org.evensteven.phone.service

import org.evensteven.phone.R
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ScreeningNote
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.screenedRowFormatRes
import org.evensteven.phone.model.screeningNoticeRes
import org.evensteven.phone.model.withScreeningNotice
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenedIncomingTest {
    private val reason = RejectReason.WITHHELD

    private fun step(action: CallAction) = sipIncomingStep(ScreeningDecision.Apply(action, reason))

    private fun call(action: CallAction?, phase: CallPhase = CallPhase.INCOMING) = UnifiedCallInfo(
        callId = "c", transportType = CallTransportType.SIP, lineId = null, lineLabel = "Line",
        remoteNumber = "100", remoteName = "100", isIncoming = true, phase = phase,
        screening = action?.let { ScreeningNote(it.key, reason.name) },
    )

    @Test fun `every action on a SIP line`() {
        assertEquals(SipIncomingStep.Publish(null), sipIncomingStep(ScreeningDecision.AllowRing))
        assertEquals(SipIncomingStep.Publish(null), sipIncomingStep(ScreeningDecision.Abandon))
        assertEquals(SipIncomingStep.Refuse(reason), sipIncomingStep(ScreeningDecision.Reject(reason)))
        assertEquals(SipIncomingStep.LeaveUnanswered(reason), step(CallAction.SILENT))
        for (action in listOf(CallAction.WARN, CallAction.TONE, CallAction.SILENT_NOTIFY)) {
            assertEquals(SipIncomingStep.Publish(ScreeningNote(action.key, "WITHHELD")), step(action))
        }
    }

    @Test fun `only silent actions ring quietly and only TONE uses the screening tone`() {
        assertEquals(
            setOf(CallAction.SILENT_NOTIFY, CallAction.SILENT),
            CallAction.entries.filter { call(it).ringsQuietly }.toSet()
        )
        assertEquals(listOf(CallAction.TONE), CallAction.entries.filter { call(it).usesScreeningTone })
        assertFalse(call(null).ringsQuietly)
        assertFalse(call(CallAction.SILENT_NOTIFY, CallPhase.ACTIVE).ringsQuietly)
    }

    @Test fun `SIP resumes beside a quiet SIM call, and that call's end resumes nothing`() {
        val quiet = call(CallAction.SILENT_NOTIFY)
        assertNull(cellularCallHoldingSip(quiet))
        assertNull(cellularCallHoldingSip(null))
        for (other in listOf(call(null, CallPhase.ACTIVE), call(CallAction.WARN, CallPhase.ACTIVE), call(CallAction.SILENT_NOTIFY, CallPhase.ACTIVE))) {
            assertEquals(other, cellularCallHoldingSip(other))
        }
    }

    // #827: a SIM call that only rings never holds SIP, so its reject/give-up
    // arms no auto-resume and cannot unhold a SIP call the user parked.
    @Test fun `a ringing SIM call does not hold SIP`() {
        for (phase in listOf(CallPhase.INCOMING, CallPhase.RINGING)) {
            assertNull("phase=$phase", cellularCallHoldingSip(call(null, phase)))
            assertNull("phase=$phase", cellularCallHoldingSip(call(CallAction.WARN, phase)))
        }
        assertEquals(call(null, CallPhase.ON_HOLD), cellularCallHoldingSip(call(null, CallPhase.ON_HOLD)))
        assertEquals(call(null, CallPhase.DIALING), cellularCallHoldingSip(call(null, CallPhase.DIALING)))
    }

    // #827: SIP is parked at SIM answer time, including answers made outside
    // the app (headset/watch/system UI) seen as ringing -> ACTIVE.
    @Test fun `cellular answer transition is ringing to active only`() {
        for (previous in listOf(CallPhase.INCOMING, CallPhase.RINGING)) {
            assertTrue(isCellularAnswerTransition(previous, CallPhase.ACTIVE))
        }
        for ((previous, phase) in listOf(
            CallPhase.INCOMING to CallPhase.INCOMING,
            CallPhase.INCOMING to CallPhase.ON_HOLD,
            CallPhase.INCOMING to CallPhase.CONNECTING,
            CallPhase.ACTIVE to CallPhase.ACTIVE,
            CallPhase.ON_HOLD to CallPhase.ACTIVE,
            null to CallPhase.ACTIVE,
            CallPhase.INCOMING to null,
            null to null,
        )) {
            assertFalse("$previous -> $phase", isCellularAnswerTransition(previous, phase))
        }
    }

    // #827: a Telecom-requested hold arriving while the SIM call only rings
    // must not park SIP; app/user holds and resumes are never refused here.
    @Test fun `telecom hold while sim ringing is refused, other holds are not`() {
        for (phase in listOf(CallPhase.INCOMING, CallPhase.RINGING)) {
            assertTrue("phase=$phase", isTelecomHoldWhileSimRinging(true, true, phase))
        }
        for ((telecom, hold, phase) in listOf(
            Triple(false, true, CallPhase.INCOMING),
            Triple(true, false, CallPhase.INCOMING),
            Triple(true, true, CallPhase.ACTIVE),
            Triple(true, true, CallPhase.CONNECTING),
            Triple(true, true, CallPhase.ON_HOLD),
            Triple(true, true, null),
        )) {
            assertFalse(
                "telecom=$telecom hold=$hold phase=$phase",
                isTelecomHoldWhileSimRinging(telecom, hold, phase)
            )
        }
    }

    @Test fun `the missed row of a silenced call has the reason`() {
        assertEquals(reason, call(CallAction.SILENT_NOTIFY, CallPhase.ENDED).silencedReason(CallDirection.MISSED))
        assertNull(call(CallAction.SILENT_NOTIFY).silencedReason(CallDirection.REJECTED))
        assertNull(call(CallAction.SILENT_NOTIFY).silencedReason(CallDirection.INCOMING))
        assertNull(call(CallAction.WARN).silencedReason(CallDirection.MISSED))
        assertNull(call(null).silencedReason(CallDirection.MISSED))
    }

    @Test fun `the ringing call says why it is unwanted`() {
        val hidden = R.string.screening_reason_withheld
        assertEquals(R.string.screening_warning to hidden, screeningNoticeRes(call(CallAction.WARN)))
        assertEquals(R.string.screening_warning to hidden, screeningNoticeRes(call(CallAction.TONE)))
        assertEquals(R.string.screening_silenced to hidden, screeningNoticeRes(call(CallAction.SILENT_NOTIFY)))
        assertNull(screeningNoticeRes(call(null)))
        assertNull(screeningNoticeRes(call(CallAction.WARN, CallPhase.ACTIVE)))
        assertEquals("Warning: x · Line", withScreeningNotice("Warning: x", "Line"))
        assertEquals("Line", withScreeningNotice(null, "Line"))
    }

    @Test fun `a missed row is called silenced, never blocked`() {
        assertEquals(R.string.screening_silenced, screenedRowFormatRes(CallDirection.MISSED))
        assertEquals(R.string.screening_blocked, screenedRowFormatRes(CallDirection.BLOCKED))
        assertEquals(R.string.screening_blocked, screenedRowFormatRes(CallDirection.REJECTED))
        assertTrue(R.string.screening_silenced != R.string.screening_blocked)
    }

    @Test fun `beside a quiet ringing call only a call that rings aloud is shown`() {
        fun beside(decision: ScreeningDecision) = sipIncomingStep(decision, quietCallRings = true)
        for (action in listOf(CallAction.SILENT_NOTIFY, CallAction.SILENT)) {
            assertEquals(SipIncomingStep.LeaveUnanswered(reason), beside(ScreeningDecision.Apply(action, reason)))
        }
        for (action in listOf(CallAction.WARN, CallAction.TONE)) {
            assertEquals(step(action), beside(ScreeningDecision.Apply(action, reason)))
        }
        assertEquals(SipIncomingStep.Publish(null), beside(ScreeningDecision.AllowRing))
        assertEquals(SipIncomingStep.Refuse(reason), beside(ScreeningDecision.Reject(reason)))
    }

    @Test fun `only an unanswered call that is not quiet rings aloud`() {
        assertTrue(call(null).ringsAloud)
        assertTrue(call(CallAction.TONE).ringsAloud)
        assertFalse(call(CallAction.SILENT_NOTIFY).ringsAloud)
        assertFalse(call(null, CallPhase.ACTIVE).ringsAloud)
    }

    @Test fun `a SIP dial holds a SIM call, but not a held or quietly ringing one`() {
        val active = call(null, CallPhase.ACTIVE)
        assertEquals(active, cellularCallToHold(active))
        assertEquals(call(null), cellularCallToHold(call(null)))
        val answered = call(CallAction.SILENT_NOTIFY, CallPhase.ACTIVE)
        assertEquals(answered, cellularCallToHold(answered))
        assertEquals(null, cellularCallToHold(call(CallAction.SILENT_NOTIFY)))
        assertEquals(null, cellularCallToHold(call(null, CallPhase.ON_HOLD)))
        assertEquals(null, cellularCallToHold(null))
    }

    @Test fun `a quiet SIP call that ends leaves the glyph to a ringing SIM call`() {
        fun stops(sip: UnifiedCallInfo, sim: UnifiedCallInfo?) =
            SipCallTransitions.shouldStopGlyphAfterCallEnds("c", sip, null, sim?.copy(callId = "sim"))
        val quiet = call(CallAction.SILENT_NOTIFY)
        assertFalse(stops(quiet, call(null)))
        assertTrue(stops(quiet, call(null, CallPhase.ACTIVE)))
        assertTrue(stops(quiet, quiet))
        assertTrue(stops(quiet, null))
        assertTrue(stops(call(null), call(null)))
    }

    @Test fun `no swap with a call that still rings`() {
        for (primary in CallTransportType.entries) for (secondary in CallTransportType.entries) {
            fun plan(phase: CallPhase?) = UnifiedCallActionPlanner.planSwap(primary, secondary, phase)
            assertEquals(UnifiedCallActionPlanner.SwapAction.NONE, plan(CallPhase.INCOMING))
            assertEquals(plan(null), plan(CallPhase.ON_HOLD))
        }
    }

    /** Source check: the coordinator itself cannot run in a unit test. */
    @Test fun `every dial makes a quiet SIP call give way first`() {
        val source = listOf("src", "app/src")
            .map { java.io.File("$it/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt") }
            .first { it.exists() }.readText()
        val dial = source.substringAfter("private fun executeDecision(").substringBefore("fun formatRouteError(")
        for ((branch, next) in listOf(
            "is RouteDecision.PlaceCellularCall ->" to "val sipToHold = _sipActiveCall.value",
            "is RouteDecision.PlaceEmergencyCellular ->" to "telecomManager.placeCall(",
            "is RouteDecision.PlaceSipCall ->" to "SipForegroundService.start(",
        )) {
            assertTrue(branch, dial.substringAfter(branch).substringBefore(next).contains("leaveQuietSipCallToDial()"))
        }
    }
}
