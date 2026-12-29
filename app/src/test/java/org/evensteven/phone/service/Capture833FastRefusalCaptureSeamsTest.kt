package org.evensteven.phone.service

import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.ui.chainToFailureVerdict
import org.evensteven.phone.model.CallFailureDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #833 fast-refusal capture, FAILING FIRST (seams JVM).
 *
 * Device fact: sippeer peer sends 180 Ringing then final 480 (~1.5 s); call never
 * connects; dialog renders ordinary "Temporarily Unavailable" + "SIP 480" instead of
 * "No answer" + "SIP 480". Root cause: the refusal-end CauseChain published to the
 * failure slot carries no app-side ringing evidence (lastProvisionalCodes null,
 * farSideRang absent), so the PR1415 presentation gate farSideRangNoAnswer cannot fire.
 *
 * RED today (capture wiring absent); green only with the capture wiring landed.
 * classifyEnded family pins (SipCallTransitionsTest) are untouched by the wiring.
 */
class Capture833FastRefusalCaptureSeamsTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            dir = dir.parentFile ?: break
        }
        dir
    }

    private fun read(rel: String): String = File(repoRoot, rel).readText()

    // ---------------------------------------------------------------- wiring pins

    @Test
    fun voipConnection_learnsRingingEvidenceWhileItRings() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val seam = ucc.substringAfter("private fun noteProvisional(")
            .substringBefore("\n    }")
        assertTrue("ringing evidence pushed onto the tracked connection",
            seam.contains("appRingingCodes") && seam.contains("appFarSideRang"))
    }

    @Test
    fun markDisconnected_carriesRingingEvidenceIntoRefusalChain() {
        val vcs = read("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
        val seam = vcs.substringAfter("val chain = CauseChain(")
            .substringBefore("\n            )")
        assertTrue("codes gated to outgoing never-connected ends",
            seam.contains("lastProvisionalCodes = appRingingCodes.takeIf { outgoingNeverConnected }"))
        assertTrue("ringing-seen flag gated to outgoing never-connected ends",
            seam.contains("farSideRang = appFarSideRang && outgoingNeverConnected"))
        assertTrue("answered/incoming ends keep null/false",
            vcs.contains("outgoingNeverConnected = !isIncoming"))
    }

    @Test
    fun connNullCarry_carriesRingingEvidenceIntoRefusalChain() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val seam = ucc.substringAfter("val failureChain = CauseChain(")
            .substringBefore("\n            )")
        assertTrue("carry carries codes", seam.contains("lastProvisionalCodes = sipProvisional[callKey]"))
        assertTrue("carry carries flag", seam.contains("farSideRang ="))
    }

    @Test
    fun noFinalBridge_carriesRingingSeenFlag() {
        val sct = read("app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt")
        assertTrue("bridge sets farSideRang from observed codes",
            sct.contains("farSideRang = klass.lastProvisionalCodes.any"))
    }

    // ---------------------------------------------------------------- pure seams

    @Test
    fun capturedFast480AfterRinging_presentsNoAnswerWithCode() {
        // Exactly the chain Path A must publish after the wiring: sippeer 180 seen,
        // final 480, never connected, outgoing. Today the capture omits the evidence
        // (red); with wiring this shape is what reportCallFailure receives.
        val chain = CauseChain(
            telecomCode = 3, // DisconnectCause.REMOTE
            telecomLabel = "SIP 480",
            telecomDescription = "Temporarily Unavailable",
            telecomReason = "SIP 480",
            sipStatus = 480,
            isIncoming = false,
            neverConnected = true,
            lastProvisionalCodes = listOf(180),
            farSideRang = true,
        )
        val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")
        val verdict = chainToFailureVerdict(chain, words)
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("SIP 480", verdict.exactCode)
    }

    @Test
    fun capturedFast408AfterEarlyMedia_presentsNoAnswerWithCode() {
        val chain = CauseChain(
            telecomCode = 3,
            telecomLabel = "SIP 408",
            telecomDescription = "Request Timeout",
            sipStatus = 408,
            isIncoming = false,
            neverConnected = true,
            lastProvisionalCodes = listOf(183),
            farSideRang = true,
        )
        val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")
        val verdict = chainToFailureVerdict(chain, words)
        assertEquals("No answer", verdict.plainMessage)
        assertEquals("SIP 408", verdict.exactCode)
    }

    @Test
    fun answeredCallWithRingingEvidence_keepsOrdinaryVerdict() {
        val chain = CauseChain(
            telecomCode = 3,
            sipStatus = null,
            isIncoming = false,
            neverConnected = false,
            lastProvisionalCodes = listOf(180),
            farSideRang = true,
        )
        val words = CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")
        assertEquals("Call not connected", chainToFailureVerdict(chain, words).plainMessage)
    }
}
