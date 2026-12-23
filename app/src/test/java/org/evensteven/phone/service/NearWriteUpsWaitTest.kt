package org.evensteven.phone.service

import org.evensteven.phone.model.WriteUpWait
import org.junit.Assert.assertEquals
import org.junit.Test

/** #834: why a pending write-up waits - in a call, then hot, then battery low. */
class NearWriteUpsWaitTest {
    @Test
    fun theOrderIsCallThenHotThenBattery() {
        assertEquals(WriteUpWait.IN_CALL, NearWriteUps.waitReason(inCall = true, hot = true, batteryLow = true))
        assertEquals(WriteUpWait.IN_CALL, NearWriteUps.waitReason(inCall = true, hot = false, batteryLow = false))
        assertEquals(WriteUpWait.HOT, NearWriteUps.waitReason(inCall = false, hot = true, batteryLow = true))
        assertEquals(WriteUpWait.BATTERY_LOW, NearWriteUps.waitReason(inCall = false, hot = false, batteryLow = true))
        assertEquals(WriteUpWait.NONE, NearWriteUps.waitReason(inCall = false, hot = false, batteryLow = false))
    }
}
