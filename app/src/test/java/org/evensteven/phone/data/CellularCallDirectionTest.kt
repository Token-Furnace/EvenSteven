package org.evensteven.phone.data

import android.provider.CallLog.Calls
import org.evensteven.phone.model.CallDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class CellularCallDirectionTest {
    @Test fun preservesEachSystemDisposition() {
        assertEquals(CallDirection.INCOMING, cellularCallDirection(Calls.INCOMING_TYPE))
        assertEquals(CallDirection.OUTGOING, cellularCallDirection(Calls.OUTGOING_TYPE))
        assertEquals(CallDirection.MISSED, cellularCallDirection(Calls.MISSED_TYPE))
        assertEquals(CallDirection.REJECTED, cellularCallDirection(Calls.REJECTED_TYPE))
        assertEquals(CallDirection.BLOCKED, cellularCallDirection(Calls.BLOCKED_TYPE))
        assertEquals(CallDirection.ANSWERED_ELSEWHERE, cellularCallDirection(Calls.ANSWERED_EXTERNALLY_TYPE))
        assertEquals(CallDirection.VOICEMAIL, cellularCallDirection(Calls.VOICEMAIL_TYPE))
    }

    @Test fun unknownTypesDoNotInventOutgoingCalls() {
        assertEquals(CallDirection.UNKNOWN, cellularCallDirection(0))
        assertEquals(CallDirection.UNKNOWN, cellularCallDirection(Int.MAX_VALUE))
    }
}
