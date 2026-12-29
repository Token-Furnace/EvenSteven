package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingSpamWarningTest {
    private val verdict = ScamCallCheckVerdict("suspicious", 27)
    private val ringing = UnifiedCallInfo(
        callId = "ring", transportType = CallTransportType.CELLULAR, lineId = null,
        lineLabel = "SIM", remoteNumber = "+12025550143", remoteName = "",
        isIncoming = true, phase = CallPhase.INCOMING, scamVerdict = verdict,
    )

    @Test fun aNamedListWinsEvenWhenBothApply() {
        val both = ringing.copy(spamListName = "Example")
        assertEquals(IncomingSpamWarning.Listed("Example"), both.incomingSpamWarning())
        assertEquals(both.incomingSpamWarning(), both.copy(scamVerdict = null).incomingSpamWarning())
    }

    @Test fun onlyCanonicalNumberPagesCanBeOpened() {
        val page = "https://scamcallcheck.com/number/12025550143"
        fun target(url: String): String? {
            val call = ringing.copy(scamVerdict = verdict.copy(canonicalUrl = url))
            return (call.incomingSpamWarning() as IncomingSpamWarning.Online).page
        }
        assertEquals(page, target(page))
        for (bad in listOf(
            "$page#report", "$page?next=other", "$page/extra", page.replace("https:", "http:"),
            page.replace(".com/", ".com.example/"), page.replace("/number/", "/api/number/"),
            page.dropLast(4), page + "00000", page.dropLast(1) + "x"
        )) assertNull(bad, target(bad))
    }

    @Test fun onlyAnIncomingRingingCallCanWarn() {
        for (phase in CallPhase.entries - CallPhase.INCOMING) {
            val call = ringing.copy(phase = phase)
            assertNull(phase.name, call.incomingSpamWarning())
            assertNull(phase.name, call.copy(spamListName = "Example").incomingSpamWarning())
        }
        assertNull(ringing.copy(isIncoming = false).incomingSpamWarning())
    }

    @Test fun onlyAnExplicitSuspiciousVerdictWarns() {
        assertNull(ringing.copy(scamVerdict = null).incomingSpamWarning())
        for (risk in listOf("allowed", null, "SUSPICIOUS")) {
            assertNull(ringing.copy(scamVerdict = verdict.copy(riskLevel = risk)).incomingSpamWarning())
        }
    }

    @Test fun onlyPositiveReportCountsAreShown() {
        for (count in listOf(null, -1, 0, 1, 27)) {
            val call = ringing.copy(scamVerdict = verdict.copy(reportCount = count))
            val expected = if (count == 1 || count == 27) count else null
            assertEquals(IncomingSpamWarning.Online(expected), call.incomingSpamWarning())
        }
    }
}
