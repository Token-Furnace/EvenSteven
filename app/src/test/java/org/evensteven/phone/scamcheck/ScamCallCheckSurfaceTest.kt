package org.evensteven.phone.scamcheck

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 pure-logic pins for the ScamCallCheck surface: chip visibility,
 * canonical-link hostile cases, count-line choice and the callId-bound
 * lifecycle (answer clears, end clears, next call clean). Hostile cases use
 * made-up shapes only; no real caller numbers anywhere.
 */
class ScamCallCheckSurfaceTest {

    private fun verdict(level: String? = "suspicious", count: Int? = 27, url: String? = "https://scamcallcheck.com/number/5550100") =
        ScamCallCheckVerdict(riskLevel = level, reportCount = count, canonicalUrl = url)

    @Test
    fun chipVisible_suspiciousWhileRinging() {
        assertTrue(ScamCallCheckSurface.chipVisible(verdict(), CallPhase.INCOMING))
    }

    @Test
    fun chipVisible_otherLevelsShowNothing() {
        listOf("clean", "low", "medium", "high", "", "Suspicious", " suspicious ", null)
            .forEach { level ->
                assertFalse("level=$level", ScamCallCheckSurface.chipVisible(verdict(level = level), CallPhase.INCOMING))
            }
        assertFalse(ScamCallCheckSurface.chipVisible(null, CallPhase.INCOMING))
    }

    @Test
    fun chipVisible_onlyWhileRinging() {
        val v = verdict()
        enumValues<CallPhase>().forEach { phase ->
            val expected = phase == CallPhase.INCOMING
            assertEquals("phase=$phase", expected, ScamCallCheckSurface.chipVisible(v, phase))
        }
    }

    @Test
    fun validatedCanonical_acceptsHttpsExactHost() {
        assertEquals(
            "https://scamcallcheck.com/number/5550100",
            ScamCallCheckSurface.validatedCanonical("https://scamcallcheck.com/number/5550100")
        )
    }

    @Test
    fun validatedCanonical_httpDowngradePlainText() {
        assertNull(ScamCallCheckSurface.validatedCanonical("http://scamcallcheck.com/number/5550100"))
    }

    @Test
    fun validatedCanonical_lookalikeHostsPlainText() {
        listOf(
            "https://scamcallcheck.com.evil.example/number/5550100",
            "https://evil-scamcallcheck.com/number/5550100",
            "https://scamcallcheck.co/number/5550100",
            "https://scamcallcheck.com.example/number/5550100",
            "https://scamcallcheck.com@evil.example/",
            "https://user:pass@scamcallcheck.com.evil.example/"
        ).forEach { url ->
            assertNull("lookalike $url", ScamCallCheckSurface.validatedCanonical(url))
        }
    }

    @Test
    fun validatedCanonical_missingFieldPlainText() {
        assertNull(ScamCallCheckSurface.validatedCanonical(null))
        assertNull(ScamCallCheckSurface.validatedCanonical(""))
        assertNull(ScamCallCheckSurface.validatedCanonical("   "))
        assertNull(ScamCallCheckSurface.validatedCanonical("not a url"))
        assertNull(ScamCallCheckSurface.validatedCanonical("https://"))
        assertNull(ScamCallCheckSurface.validatedCanonical("ftp://scamcallcheck.com/x"))
    }

    @Test
    fun reportCountLine_zeroAbsentOmit() {
        listOf<Int?>(null, 0, -5).forEach { count ->
            assertFalse("count=$count", ScamCallCheckSurface.reportCountLineShown(count))
        }
        assertTrue(ScamCallCheckSurface.reportCountLineShown(1))
        assertTrue(ScamCallCheckSurface.reportCountLineShown(27))
    }

    @Test
    fun verdictApplies_answerClears() {
        assertFalse(ScamCallCheckSurface.verdictApplies("call-1", CallPhase.ACTIVE, "call-1"))
        assertFalse(ScamCallCheckSurface.verdictApplies("call-1", CallPhase.CONNECTING, "call-1"))
    }

    @Test
    fun verdictApplies_endClears() {
        listOf(CallPhase.DISCONNECTING, CallPhase.ENDED, CallPhase.IDLE, CallPhase.ON_HOLD).forEach { phase ->
            assertFalse("phase=$phase", ScamCallCheckSurface.verdictApplies("call-1", phase, "call-1"))
        }
    }

    @Test
    fun verdictApplies_nextCallClean() {
        assertTrue(ScamCallCheckSurface.verdictApplies("call-2", CallPhase.INCOMING, "call-2"))
        assertFalse(ScamCallCheckSurface.verdictApplies("call-1", CallPhase.INCOMING, "call-2"))
        assertFalse(ScamCallCheckSurface.verdictApplies(null, CallPhase.INCOMING, "call-2"))
    }
}
