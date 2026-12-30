package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ES-PEI23 verdict liveness for the ringing ScamCallCheck chip: only while that same call rings with a suspicious verdict. */
class ScamCallCheckChipGateTest {

    private fun suspicious() = ScamCallCheckVerdict(riskLevel = "suspicious", reportCount = 27, canonicalUrl = "https://scamcallcheck.com/api/number/18005550143")

    @Test
    fun showsOnlyWhileRingingWithSuspiciousVerdict() {
        assertTrue(scamChipVisible(suspicious(), CallPhase.INCOMING))
    }

    @Test
    fun answeredCallClearsTheChip() {
        CallPhase.entries.filter { it != CallPhase.INCOMING }.forEach { phase ->
            assertFalse("phase $phase clears the chip", scamChipVisible(suspicious(), phase))
        }
    }

    @Test
    fun nullVerdictShowsNothing() {
        assertFalse(scamChipVisible(null, CallPhase.INCOMING))
    }

    @Test
    fun nonSuspiciousRiskShowsNothing() {
        assertFalse(scamChipVisible(ScamCallCheckVerdict(riskLevel = "allowed"), CallPhase.INCOMING))
        assertFalse(scamChipVisible(ScamCallCheckVerdict(riskLevel = null), CallPhase.INCOMING))
        assertFalse(scamChipVisible(ScamCallCheckVerdict(riskLevel = "SUSPICIOUS"), CallPhase.INCOMING))
    }

    @Test
    fun reportCountLineShownOnlyForPositiveCount() {
        assertTrue(reportCountLineShown(27))
        assertFalse(reportCountLineShown(0))
        assertFalse(reportCountLineShown(null))
        assertFalse(reportCountLineShown(-1))
    }
}