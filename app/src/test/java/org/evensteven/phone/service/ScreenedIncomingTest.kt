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
}
