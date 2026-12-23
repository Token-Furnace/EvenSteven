package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScreenedCallTest {
    private fun row(at: Long, direction: CallDirection = CallDirection.BLOCKED) = UnifiedCallRecord(
        uniqueKey = "k$at", transportType = CallTransportType.CELLULAR, lineId = null, lineLabel = "SIM",
        remoteNumber = "", remoteName = "", direction = direction, timestampMs = at, durationSec = 0,
    )

    private val screened = listOf(ScreenedCall("CELLULAR", 10_000, "WITHHELD"), ScreenedCall("SIP", 50_000, "FOREIGN"))

    private fun reason(row: UnifiedCallRecord) = withBlockReasons(listOf(row), screened).single().blockReason

    @Test fun `reason goes only to the blocked call it belongs to`() {
        assertEquals("WITHHELD", reason(row(10_400)))
        assertEquals(null, reason(row(13_000)))
        assertEquals(null, reason(row(10_000, CallDirection.INCOMING)))
        assertEquals("SIP reason must not reach a SIM row", null, reason(row(50_000)))
    }

    @Test fun `silenced and refused calls get their reason too`() {
        assertEquals("WITHHELD", reason(row(10_000, CallDirection.MISSED)))
        assertEquals("WITHHELD", reason(row(10_000, CallDirection.REJECTED)))
    }

    @Test fun `another missed call a moment later stays without reason`() {
        val rows = withBlockReasons(
            listOf(row(11_000, CallDirection.MISSED), row(10_000, CallDirection.MISSED)), screened
        )
        assertEquals(listOf(null, "WITHHELD"), rows.map { it.blockReason })
    }

    @Test fun `block reasons are touched only by the encrypted store code`() {
        val users = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.readText().contains("screened_calls") }
            .map { it.name }.toSet()
        assertTrue("UnifiedCallLogRepository.kt" in users)
        // The #1034 import copies rows from the old file into the same encrypted store.
        val allowed = setOf("CallHistorySchema.kt", "UnifiedCallLogRepository.kt", "LegacyCallHistoryImport.kt")
        assertEquals(emptySet<String>(), users - allowed)
    }
}
