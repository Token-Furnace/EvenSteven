package org.evensteven.phone.service

import org.evensteven.phone.remote.SeenStateMapper
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #532 failing-first repro, coordinator-side seen-JSON remainder:
 * ported from lane audit/532-repro @d6f2e9760 (test-only) - the two
 * acceptance-#2 field tests seenJsonLastEndRecordsRequestType and
 * seenJsonLastEndRecordsRejectedMedia. The reason-phrase test of that class
 * is deliberately NOT ported: phrase-in-seen stays out of scope pending the
 * owner ruling (code fields only).
 */
class Sip532IssueAcceptanceReproTest {

    @Test
    fun seenJsonLastEndRecordsRequestType() {
        // Issue #532 acceptance: request type (initial INVITE vs re-INVITE).
        val summary = SipCallTransitions.CallEndSummary(
            code = 488,
            locallyEnded = false,
            connected = false,
            incoming = false,
            video = true,
            endedAtMs = 1_700_000_000_000L,
            endedElapsedMs = 123_456L,
        )
        val wire = SeenStateMapper.callEnd(summary).toTelemetryJson()
        assertTrue("request type must reach the seen JSON", wire.contains("requestType"))
    }

    @Test
    fun seenJsonLastEndRecordsRejectedMedia() {
        // Issue #532 acceptance: the rejected media (m=video).
        val summary = SipCallTransitions.CallEndSummary(
            code = 488,
            locallyEnded = false,
            connected = false,
            incoming = false,
            video = true,
            endedAtMs = 1_700_000_000_000L,
            endedElapsedMs = 123_456L,
        )
        val wire = SeenStateMapper.callEnd(summary).toTelemetryJson()
        assertTrue(
            "rejected media must reach the seen JSON",
            wire.contains("m=video") || wire.contains("rejectedMedia")
        )
    }
}
