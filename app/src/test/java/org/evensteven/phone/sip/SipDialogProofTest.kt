package org.evensteven.phone.sip

import org.evensteven.phone.model.SipDialogEvidence
import org.evensteven.phone.model.SipDialogMedia
import org.evensteven.phone.model.SipDialogProofEngine
import org.evensteven.phone.model.SipDialogProofOutcome
import org.evensteven.phone.model.SipDialogProofUnknown
import org.evensteven.phone.model.SipDialogSignaling
import org.evensteven.phone.model.SipDialogTeardown
import org.evensteven.phone.model.evaluateSipDialogProof
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #54 correlator pins: one dialog, all segments, or an exact
 * Unknown reason — evidence combined across calls never passes.
 */
class SipDialogProofTest {

    private fun signaling(
        dialogId: String = "dlg-1",
        authenticated: Boolean = true,
        answered: Boolean = true,
    ) = SipDialogSignaling(dialogId, authenticated, answered)

    private fun media(
        dialogId: String = "dlg-1",
        relay: Boolean = true,
        outbound: Boolean = true,
        inbound: Boolean = true,
    ) = SipDialogMedia(dialogId, relay, outbound, inbound)

    private fun teardown(dialogId: String = "dlg-1", complete: Boolean = true) =
        SipDialogTeardown(dialogId, complete)

    private fun acceptedEvidence() = SipDialogEvidence(
        signaling = signaling(),
        media = media(),
        teardown = teardown(),
    )

    private fun unknown(evidence: SipDialogEvidence): SipDialogProofUnknown {
        val outcome = evaluateSipDialogProof(evidence)
        assertTrue("expected Unknown but was $outcome", outcome is SipDialogProofOutcome.Unknown)
        return (outcome as SipDialogProofOutcome.Unknown).reason
    }

    @Test
    fun acceptedRunCorrelatesOnOneDialog() {
        assertEquals(
            SipDialogProofOutcome.Accepted("dlg-1"),
            evaluateSipDialogProof(acceptedEvidence())
        )
    }

    @Test
    fun linphoneEvidenceIsUnsupportedEvenWhenSegmentsCorrelate() {
        assertEquals(
            SipDialogProofUnknown.UNSUPPORTED_ENGINE,
            unknown(acceptedEvidence().copy(engine = SipDialogProofEngine.LINPHONE))
        )
    }

    @Test
    fun registrationOnlyIsRejectedAsSuch() {
        assertEquals(
            SipDialogProofUnknown.REGISTRATION_ONLY,
            unknown(SipDialogEvidence(registrationOnly = true))
        )
    }

    @Test
    fun missingSignalingIsRejected() {
        assertEquals(
            SipDialogProofUnknown.MISSING_SIGNALING,
            unknown(SipDialogEvidence(media = media(), teardown = teardown()))
        )
    }

    @Test
    fun unauthenticatedAndUnansweredSignalingAreRejected() {
        assertEquals(
            SipDialogProofUnknown.UNAUTHENTICATED_SIGNALING,
            unknown(acceptedEvidence().copy(signaling = signaling(authenticated = false)))
        )
        assertEquals(
            SipDialogProofUnknown.UNANSWERED_DIALOG,
            unknown(acceptedEvidence().copy(signaling = signaling(answered = false)))
        )
    }

    @Test
    fun blankDialogIdCannotCorrelate() {
        assertEquals(
            SipDialogProofUnknown.DIALOG_MISMATCH,
            unknown(acceptedEvidence().copy(signaling = signaling(dialogId = "")))
        )
    }

    @Test
    fun missingMediaIsRejected() {
        assertEquals(
            SipDialogProofUnknown.MISSING_MEDIA,
            unknown(SipDialogEvidence(signaling = signaling(), teardown = teardown()))
        )
    }

    @Test
    fun mismatchedMediaDialogIsRejected() {
        assertEquals(
            SipDialogProofUnknown.DIALOG_MISMATCH,
            unknown(acceptedEvidence().copy(media = media(dialogId = "dlg-2")))
        )
    }

    @Test
    fun directMediaWithoutRelayIsRejected() {
        assertEquals(
            SipDialogProofUnknown.DIRECT_MEDIA_NOT_RELAYED,
            unknown(acceptedEvidence().copy(media = media(relay = false)))
        )
    }

    @Test
    fun oneWayAndUnprotectedMediaAreRejected() {
        assertEquals(
            SipDialogProofUnknown.ONE_WAY_MEDIA,
            unknown(acceptedEvidence().copy(media = media(inbound = false)))
        )
        assertEquals(
            SipDialogProofUnknown.ONE_WAY_MEDIA,
            unknown(acceptedEvidence().copy(media = media(outbound = false)))
        )
        assertEquals(
            SipDialogProofUnknown.UNPROTECTED_MEDIA,
            unknown(
                acceptedEvidence().copy(
                    media = media(outbound = false, inbound = false)
                )
            )
        )
    }

    @Test
    fun missingMismatchedAndIncompleteTeardownAreRejected() {
        assertEquals(
            SipDialogProofUnknown.MISSING_TEARDOWN,
            unknown(SipDialogEvidence(signaling = signaling(), media = media()))
        )
        assertEquals(
            SipDialogProofUnknown.DIALOG_MISMATCH,
            unknown(acceptedEvidence().copy(teardown = teardown(dialogId = "dlg-2")))
        )
        assertEquals(
            SipDialogProofUnknown.INCOMPLETE_TEARDOWN,
            unknown(acceptedEvidence().copy(teardown = teardown(complete = false)))
        )
    }

    @Test
    fun dialogMismatchBeatsLaterIncompleteTeardown() {
        // First-failure precedence: cross-call evidence is reported even
        // when teardown is also incomplete.
        val evidence = acceptedEvidence().copy(
            media = media(dialogId = "dlg-2"),
            teardown = teardown(complete = false),
        )
        assertEquals(SipDialogProofUnknown.DIALOG_MISMATCH, unknown(evidence))
    }
}
