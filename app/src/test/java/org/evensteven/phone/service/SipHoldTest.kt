package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SipHoldTest {
    private val active = UnifiedCallInfo(
        callId = "a", transportType = CallTransportType.SIP, lineId = null,
        lineLabel = "Test", remoteNumber = "", remoteName = "", isIncoming = false,
        phase = CallPhase.ACTIVE,
    )

    @Test
    fun staleOrMissingCallNeverReachesEngine() {
        assertNull(acceptedSipHold("a", true, { null }) { error("unexpected command") })
        assertNull(acceptedSipHold("b", true, { active }) { error("unexpected command") })
    }

    @Test
    fun rejectedHoldAndResumePublishNothing() {
        val held = active.copy(isOnHold = true, phase = CallPhase.ON_HOLD)
        assertNull(acceptedSipHold("a", true, { active }) { false })
        assertNull(acceptedSipHold("a", false, { held }) { false })
        assertEquals(held, acceptedSipHold("a", true, { active }) { true })
        assertEquals(active, acceptedSipHold("a", false, { held }) { true })
    }

    @Test
    fun callbacksCannotBeOverwrittenEvenWhenTheKeyIsReused() {
        for (after in listOf(null, active.copy(), active.copy(callId = "b"))) {
            var current: UnifiedCallInfo? = active
            assertNull(acceptedSipHold("a", true, { current }) {
                current = after
                true
            })
        }
    }
}
