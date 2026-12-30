package org.evensteven.phone.model

import org.evensteven.phone.telecom.presentationDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IncomingSpamWarningTest {
    private val verdict = ScamCallCheckVerdict("suspicious", 27)
    private val ringing = UnifiedCallInfo(
        callId = "ring", transportType = CallTransportType.CELLULAR,
        lineId = CallLineId.Sim("com.example", "com.example.Telephony", "handle-1", 0),
        lineLabel = "SIM", remoteNumber = "+12025550143", remoteName = "",
        isIncoming = true, phase = CallPhase.INCOMING, scamVerdict = verdict,
    )

    @Test fun aNamedListWinsEvenWhenBothApply() {
        val both = ringing.copy(spamListName = "Example")
        assertEquals(IncomingSpamWarning.Listed("Example"), both.incomingSpamWarning())
        assertEquals(both.incomingSpamWarning(), both.copy(scamVerdict = null).incomingSpamWarning())
    }

    @Test fun hiddenSimSnapshotCannotExposeAnEarlierVerdict() {
        val page = "https://scamcallcheck.com/number/12025550143"
        val visible = ringing.copy(scamVerdict = verdict.copy(canonicalUrl = page))
        assertEquals(IncomingSpamWarning.Online(27, page), visible.incomingSpamWarning())
        assertNull(visible.copy(remoteNumber = "").incomingSpamWarning())
    }

    @Test fun unlockRechecksNumberPresentationEvenWithAStaleVisibleSnapshot() {
        val page = "https://scamcallcheck.com/number/12025550143"
        val visible = ringing.copy(scamVerdict = verdict.copy(canonicalUrl = page))
        val launches = mutableListOf<String>()
        var presentation = presentationDecision(1, 1)
        // Hold the success callback while Android asks for a PIN. The call ID, line,
        // raw handle and even the coordinator snapshot stay identical throughout.
        val onUnlocked = {
            visible.openSpamPageIfCurrent(page, visible, { presentation }) { launches.add(it) }
        }
        assertEquals(emptyList<String>(), launches)
        presentation = presentationDecision(2, 1)
        onUnlocked()
        assertEquals(emptyList<String>(), launches)
        presentation = presentationDecision(1, 1)
        onUnlocked()
        assertEquals(listOf(page), launches)
    }

    @Test fun unlockRejectsMissingOrIneligiblePresentationAndSupersededWarnings() {
        val page = "https://scamcallcheck.com/number/12025550143"
        val visible = ringing.copy(scamVerdict = verdict.copy(canonicalUrl = page))
        val launches = mutableListOf<String>()
        for (handle in listOf(null, 3, 4, 5, 99)) {
            visible.openSpamPageIfCurrent(page, visible, { handle?.let { presentationDecision(it, 1) } }) {
                launches.add(it)
            }
        }
        for (live in listOf(
            null, visible.copy(callId = "next"), visible.copy(transportType = CallTransportType.SIP),
            visible.copy(phase = CallPhase.ACTIVE), visible.copy(remoteNumber = ""),
            visible.copy(spamListName = "Example"), visible.copy(scamVerdict = null),
            visible.copy(scamVerdict = verdict.copy(canonicalUrl = page.dropLast(1) + "4")),
        )) {
            visible.openSpamPageIfCurrent(page, live, { presentationDecision(1, 1) }) { launches.add(it) }
        }
        assertEquals(emptyList<String>(), launches)
        visible.openSpamPageIfCurrent(page, visible, { presentationDecision(1, 2) }) { launches.add(it) }
        assertEquals(listOf(page), launches)
        val sip = visible.copy(transportType = CallTransportType.SIP, lineId = null)
        sip.openSpamPageIfCurrent(page, sip, { error("SIP has no SIM presentation") }) { launches.add(it) }
        assertEquals(listOf(page, page), launches)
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
