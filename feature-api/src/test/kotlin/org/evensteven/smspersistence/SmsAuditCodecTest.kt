package org.evensteven.smspersistence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R1 repair D codec pins: the stored audit row decode is fail-closed. A
 * legacy row (written before the line column existed) decodes unknown-line
 * null - the line is never guessed - and an unknown decision name decodes
 * null instead of being guessed as BLOCKED/ALLOWED.
 */
class SmsAuditCodecTest {

    private fun row(
        decision: String? = "BLOCKED",
        line: Any? = null,
        messageId: String = "7",
        sender: String = "+15550100",
        reason: String = "EXPLICIT_DENY",
        timestampMs: Long = 99L,
    ): Map<String, Any?> = mapOf(
        "id" to 1L,
        "message_id" to messageId,
        "sender" to sender,
        "decision" to decision,
        "reason" to reason,
        "timestamp_ms" to timestampMs,
        "line" to line,
    )

    @Test
    fun legacyRowWithoutLineColumnDecodesUnknownLineNeverGuessed() {
        // A pre-fix row: the map has no line key at all (column absent).
        val legacy = row().minus("line")
        val decoded = SmsAuditEntry.fromStorage(legacy)
        assertEquals("7", decoded?.messageId)
        assertEquals(SmsDecision.BLOCKED, decoded?.decision)
        assertNull("the unknown line is never guessed", decoded?.line)
    }

    @Test
    fun nullAndBlankLineDecodeUnknownNeverGuessed() {
        assertNull(SmsAuditEntry.fromStorage(row(line = null))?.line)
        assertNull(SmsAuditEntry.fromStorage(row(line = ""))?.line)
        assertNull(SmsAuditEntry.fromStorage(row(line = "   "))?.line)
    }

    @Test
    fun storedLineRoundTrips() {
        val decoded = SmsAuditEntry.fromStorage(row(line = "carrier:2"))
        assertEquals("carrier:2", decoded?.line)
    }

    @Test
    fun wrongTypedLineNeverGuessed() {
        // A numeric column value is not a line key: decode unknown, never coerce.
        assertNull(SmsAuditEntry.fromStorage(row(line = 7))?.line)
    }

    @Test
    fun unknownDecisionNameNeverGuessed() {
        assertNull("unknown decision must fail closed, not default", SmsAuditEntry.fromStorage(row(decision = "WEIRD_REJECT")))
        assertNull(SmsAuditEntry.fromStorage(row(decision = "")))
        assertNull(SmsAuditEntry.fromStorage(row(decision = null)))
    }

    @Test
    fun legacyDecisionNamesStillDecode() {
        assertEquals(SmsDecision.BLOCKED, SmsAuditEntry.fromStorage(row(decision = "BLOCKED"))?.decision)
        assertEquals(SmsDecision.ALLOWED, SmsAuditEntry.fromStorage(row(decision = "ALLOWED"))?.decision)
    }

    @Test
    fun distinctDecisionsHaveDistinctStoredNames() {
        assertEquals("BLOCKED", SmsDecision.BLOCKED.name)
        assertEquals("SILENT_REJECT", SmsDecision.SILENT_REJECT.name)
        assertEquals("ALLOWED", SmsDecision.ALLOWED.name)
        assertEquals(SmsDecision.BLOCKED, SmsDecision.fromStorage("BLOCKED"))
        assertEquals(SmsDecision.SILENT_REJECT, SmsDecision.fromStorage("SILENT_REJECT"))
        assertEquals(SmsDecision.ALLOWED, SmsDecision.fromStorage("ALLOWED"))
        assertNull(SmsDecision.fromStorage("blocked"))
        assertNull(SmsDecision.fromStorage(null))
    }

    @Test
    fun malformedRowFailsClosed() {
        assertNull(SmsAuditEntry.fromStorage(row().minus("message_id")))
        assertNull(SmsAuditEntry.fromStorage(row().minus("sender")))
        assertNull(SmsAuditEntry.fromStorage(row().minus("decision")))
        assertNull(SmsAuditEntry.fromStorage(row().minus("timestamp_ms")))
        assertNull(SmsAuditEntry.fromStorage(emptyMap()))
    }
}
