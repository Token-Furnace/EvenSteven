package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #50 F1: the shared per-call encryption guard.
 *
 * Exact-mode semantics (the baresip precedent): a mandatory pin forwards only
 * the exact negotiated mode; encrypted-but-different is still a termination,
 * and a mandatory flag on NONE mode requires nothing (never an inverted
 * pin of NONE that would demand clear media).
 */
class EncryptionGuardTest {

    private fun required(mode: SipMediaEncryption, mandatory: Boolean) =
        EncryptionGuard.requiredEncryption(mode, mandatory)

    private fun decide(
        mode: SipMediaEncryption,
        mandatory: Boolean,
        negotiated: SipMediaEncryption,
    ) = EncryptionGuard.decide(required(mode, mandatory), negotiated)

    // ------------------------------------------------ requiredEncryption table

    @Test
    fun requiredEncryptionTruthTable() {
        assertNull(required(SipMediaEncryption.NONE, mandatory = true))
        assertNull(required(SipMediaEncryption.NONE, mandatory = false))
        assertEquals(SipMediaEncryption.SRTP, required(SipMediaEncryption.SRTP, mandatory = true))
        assertNull(required(SipMediaEncryption.SRTP, mandatory = false))
        assertEquals(SipMediaEncryption.DTLS, required(SipMediaEncryption.DTLS, mandatory = true))
        assertNull(required(SipMediaEncryption.DTLS, mandatory = false))
        assertEquals(SipMediaEncryption.ZRTP, required(SipMediaEncryption.ZRTP, mandatory = true))
        assertNull(required(SipMediaEncryption.ZRTP, mandatory = false))
    }

    @Test
    fun requiredEncryptionNeverReturnsNone() {
        for (mode in SipMediaEncryption.entries) {
            for (mandatory in listOf(true, false)) {
                assertNull(
                    "mode=$mode mandatory=$mandatory must not pin NONE",
                    required(mode, mandatory)?.takeIf { it == SipMediaEncryption.NONE },
                )
            }
        }
    }

    // ------------------------------------------------------------ mandatory SRTP

    @Test
    fun mandatorySrtpForwardsSrtp() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.SRTP),
        )
    }

    @Test
    fun mandatorySrtpTerminatesNone() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    @Test
    fun mandatorySrtpTerminatesDtlsExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.DTLS),
        )
    }

    @Test
    fun mandatorySrtpTerminatesZrtpExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.ZRTP),
        )
    }

    // ------------------------------------------------------------ mandatory DTLS

    @Test
    fun mandatoryDtlsForwardsDtls() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.DTLS),
        )
    }

    @Test
    fun mandatoryDtlsTerminatesSrtpExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.SRTP),
        )
    }

    @Test
    fun mandatoryDtlsTerminatesNone() {
        // EncryptionGuard.decide is the settled-snapshot guard: it has no
        // settled flag and intentionally terminates on NONE (#50). The
        // Linphone live path differs: EncryptionConfirmationPolicy holds a
        // settled DTLS/ZRTP NONE for the grace window before terminating
        // (#1212). This guard expectation is unchanged and restored verbatim.
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    // ------------------------------------------------------------ mandatory ZRTP

    @Test
    fun mandatoryZrtpForwardsOnlyZrtp() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.ZRTP),
        )
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.SRTP),
        )
        // EncryptionGuard is the settled-snapshot guard: it terminates on
        // NONE for every mandatory mode (#50). The live Linphone policy holds
        // DTLS/ZRTP NONE for the grace window before terminating (#1212);
        // see the policy tests below.
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    // --------------------------------------------------------------- optional

    @Test
    fun optionalSrtpForwardsAnyNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.SRTP, mandatory = false, negotiated),
            )
        }
    }

    @Test
    fun optionalNoneForwardsAnyNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.NONE, mandatory = false, negotiated),
            )
        }
    }

    // ------------------------------------------- NONE-mode mandatory edge (D6)

    @Test
    fun noneModeMandatoryRequiresNothingAndForwardsAlways() {
        assertNull(required(SipMediaEncryption.NONE, mandatory = true))
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.NONE, mandatory = true, negotiated),
            )
        }
    }

    // ------------------------------------------------------------- decide(null)

    @Test
    fun nullRequiredForwardsEveryNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                EncryptionGuard.decide(null, negotiated),
            )
        }
    }

    // -------------------------------------- settle policy (#46 VM136 abort)
    //
    // At Connected the params can still report NONE before negotiation
    // settles; EncryptionConfirmationPolicy holds that transient
    // observation (never forwards as protected, never terminates) and
    // only terminates on a settled or grace-sustained mismatch. The
    // settled semantics above remain EncryptionGuard.decide's contract.

    private fun confirm(
        required: SipMediaEncryption?,
        negotiated: SipMediaEncryption,
        settled: Boolean,
        firstMismatchAtMs: Long?,
        nowMs: Long,
    ) = EncryptionConfirmationPolicy.decide(
        required = required,
        negotiated = negotiated,
        settled = settled,
        firstMismatchAtMs = firstMismatchAtMs,
        nowMs = nowMs,
        graceMs = 3_000L,
    )

    @Test
    fun transientNoneAtConnectedThenSrtpForwardsWithoutTerminate() {
        // Pre-settlement NONE at Connected: hold, do not terminate.
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        // Still unsettled NONE inside the grace window: hold.
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = 1_000L, nowMs = 2_999L),
        )
        // Negotiation settles on SRTP: forward (confirmed), no terminate.
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.SRTP, settled = false, firstMismatchAtMs = 1_000L, nowMs = 3_100L),
        )
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.SRTP, settled = true, firstMismatchAtMs = 1_000L, nowMs = 3_100L),
        )
    }

    @Test
    fun sustainedNoneTerminatesOnceWindowElapsesAndWhenSettled() {
        // Sustained NONE at/after the grace window terminates, even unsettled.
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = 1_000L, nowMs = 9_000L),
        )
        // A settled NONE (StreamsRunning / settle re-check) terminates at once.
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_100L),
        )
        assertEquals(
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = null, nowMs = 1_100L),
        )
    }

    // ----------------------------- DTLS/ZRTP NONE pending handshake (#1212)
    //
    // EncryptionConfirmationPolicy is the Linphone live-path decision. It
    // keeps EncryptionGuard.decide's exact-mode termination for any non-NONE
    // mismatch (#50), but treats a settled NONE differently for DTLS/ZRTP:
    // the key exchange happens on the media path after StreamsRunning, so a
    // settled NONE there is a pending handshake, not a clear-media refusal.
    // SRTP is SDP-known, so SRTP+NONE+settled still terminates immediately.

    @Test
    fun mandatoryDtlsWithNONEatStreamsRunningHoldsNotTerminates() {
        // Issue #1212: at StreamsRunning, negotiated reports NONE for DTLS
        // because the keys have not been exchanged yet on the media path.
        // First settled observation (firstSeen not recorded yet) must Hold so
        // the engine records it and schedules the grace re-check. The old
        // code terminated here before the handshake could complete.
        assertEquals(
            "DTLS required + NONE + settled first observation -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        // Same, inside the grace window: still Hold, not Terminate.
        assertEquals(
            "DTLS required + NONE + settled within grace -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 2_999L),
        )
    }

    @Test
    fun mandatoryZrtpWithNONEatStreamsRunningHoldsNotTerminates() {
        // Issue #1212: same as the DTLS case for ZRTP.
        assertEquals(
            "ZRTP required + NONE + settled first observation -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        assertEquals(
            "ZRTP required + NONE + settled within grace -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 2_999L),
        )
    }

    @Test
    fun mandatoryDtlsGraceExpiredWithNONEStillTerminates() {
        // Unsettled (Connected) NONE sustained past grace still terminates.
        assertEquals(
            "DTLS required + NONE + unsettled past grace -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
        // The engine's settle runnable re-decides with settled = true; it must
        // terminate once the handshake never completes, not hold forever.
        assertEquals(
            "DTLS required + NONE + settled past grace -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
        // Grace boundary: 2_999 ms elapsed holds, 3_000 ms terminates.
        assertEquals(
            "DTLS required + NONE + settled 2_999 ms -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 3_999L),
        )
        assertEquals(
            "DTLS required + NONE + settled 3_000 ms -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
    }

    @Test
    fun mandatoryZrtpGraceExpiredWithNONEStillTerminates() {
        // Same grace contract for ZRTP, settled and unsettled.
        assertEquals(
            "ZRTP required + NONE + unsettled past grace -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
        assertEquals(
            "ZRTP required + NONE + settled past grace -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
        )
        assertEquals(
            "ZRTP required + NONE + settled 2_999 ms -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 3_999L),
        )
    }

    @Test
    fun mandatorySrtpWithNONEatStreamsRunningStillTerminates() {
        // Regression test: SRTP+NONE+settled MUST terminate immediately, as
        // before. SRTP is negotiated in SDP (known at StreamsRunning), so
        // NONE means it was never negotiated at all — mandatory SRTP with
        // clear media is always a termination.
        assertEquals(
            "SRTP required + NONE + settled -> Terminate (regression, unchanged)",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_100L),
        )
        // Even with no firstSeen yet: SRTP is settled/known, not pending.
        assertEquals(
            "SRTP required + NONE + settled, no firstSeen -> Terminate (regression)",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
        )
    }

    @Test
    fun dtlsRequiredMismatchTerminatesEvenUnsettled() {
        // Original #1212 wrong-mode coverage, restored: a non-NONE mode that
        // differs from the pin is an explicit negotiation result, never params
        // lag. It terminates immediately, settled or not, in both directions.
        // (The old trailing DTLS+NONE+settled -> Terminate assertion is
        // superseded: a settled DTLS NONE is a pending handshake, #1212, and
        // is covered by the Hold tests above.)
        assertEquals(
            "DTLS required, SRTP negotiated, unsettled -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.SRTP, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        assertEquals(
            "DTLS required, SRTP negotiated, settled -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.SRTP, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        assertEquals(
            "SRTP required, DTLS negotiated, unsettled -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.DTLS, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        assertEquals(
            "SRTP required, DTLS negotiated, settled -> Terminate",
            EncryptionConfirmationPolicy.Decision.Terminate,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.DTLS, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        // DTLS unsettled NONE still holds (no firstSeen yet), and exact DTLS
        // still forwards before settlement.
        assertEquals(
            "DTLS required, NONE, unsettled, no firstSeen -> Hold",
            EncryptionConfirmationPolicy.Decision.Hold,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.NONE, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
        )
        assertEquals(
            "DTLS exact, unsettled -> Forward",
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.DTLS, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
        )
    }

    @Test
    fun wrongModeTerminationAllNonNonePairsEvenUnsettled() {
        // #50 table: every non-NONE pair that is not an exact match terminates,
        // settled or not, for DTLS/ZRTP/SRTP.
        val modes = listOf(SipMediaEncryption.SRTP, SipMediaEncryption.DTLS, SipMediaEncryption.ZRTP)
        for (required in modes) {
            for (negotiated in modes) {
                if (required == negotiated) continue
                for (settled in listOf(false, true)) {
                    assertEquals(
                        "required=$required negotiated=$negotiated settled=$settled -> Terminate",
                        EncryptionConfirmationPolicy.Decision.Terminate,
                        confirm(required, negotiated, settled, firstMismatchAtMs = null, nowMs = 1_000L),
                    )
                }
            }
        }
    }

    @Test
    fun dtlsZrtpNONEsettledThenGraceExpiryTerminates() {
        // Issue #1212 engine-loop contract: the first settled observation has
        // firstMismatchAtMs == null, so the Hold branch records it and
        // scheduleEncryptionSettle re-decides with settled = true when the
        // grace runnable fires. Model that two-step contract: the first
        // observation holds, then the grace re-check terminates. Before the
        // #1212 policy fix the second step held forever.
        for (mode in listOf(SipMediaEncryption.DTLS, SipMediaEncryption.ZRTP)) {
            assertEquals(
                "$mode first settled observation (firstSeen null) -> Hold",
                EncryptionConfirmationPolicy.Decision.Hold,
                confirm(mode, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = null, nowMs = 1_000L),
            )
            assertEquals(
                "$mode grace re-check (firstSeen recorded, past grace) -> Terminate",
                EncryptionConfirmationPolicy.Decision.Terminate,
                confirm(mode, SipMediaEncryption.NONE, settled = true, firstMismatchAtMs = 1_000L, nowMs = 4_000L),
            )
        }
    }

    @Test
    fun exactMatchForwardsEvenAtStreamsRunning() {
        // Exact matches Forward even when the settlement observation triggers
        // a re-check; these are the "confirmed" path.
        assertEquals(
            "DTLS exact at settled -> Forward",
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.DTLS, SipMediaEncryption.DTLS, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_001L),
        )
        assertEquals(
            "ZRTP exact at settled -> Forward",
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.ZRTP, SipMediaEncryption.ZRTP, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_001L),
        )
        assertEquals(
            "SRTP exact at settled -> Forward",
            EncryptionConfirmationPolicy.Decision.Forward,
            confirm(SipMediaEncryption.SRTP, SipMediaEncryption.SRTP, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_001L),
        )
    }

    @Test
    fun optionalNONEforwardsAtSettledUnchanged() {
        // Optional mode behavior unchanged. None-required + ANY negotiated
        // mode -> Forward, settled or not.
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "optional: negotiated=$negotiated unsettled -> Forward",
                EncryptionConfirmationPolicy.Decision.Forward,
                confirm(null, negotiated, settled = false, firstMismatchAtMs = 1_000L, nowMs = 1_001L),
            )
            assertEquals(
                "optional: negotiated=$negotiated settled -> Forward",
                EncryptionConfirmationPolicy.Decision.Forward,
                confirm(null, negotiated, settled = true, firstMismatchAtMs = 1_000L, nowMs = 1_001L),
            )
        }
    }

    // --------------------------------- posted-termination race (#284 HOLD)
    //
    // A Terminate decision posts a deferred runnable on the main handler.
    // If negotiation settles to Forward before that runnable executes,
    // the pane must not hang up the now-protected call: the posted
    // termination re-decides with fresh params and is suppressed when
    // the hold was cancelled or the fresh decision would Forward.

    @Test
    fun postedTerminationSuppressedWhenForwardSettlesAfterPosting() {
        var negotiated = SipMediaEncryption.NONE
        var executions = 0
        val termination = DeferredEncryptionTermination(
            requiredNow = { SipMediaEncryption.SRTP },
            negotiatedNow = { negotiated },
            action = { executions++ },
        )
        // Posted while mismatched (NONE vs mandatory SRTP); negotiation
        // then settles on SRTP before the posted runnable runs.
        negotiated = SipMediaEncryption.SRTP
        termination.run()
        assertEquals(0, executions)
    }

    @Test
    fun postedTerminationSuppressedWhenHoldCancelledAfterPosting() {
        var executions = 0
        val termination = DeferredEncryptionTermination(
            requiredNow = { SipMediaEncryption.SRTP },
            negotiatedNow = { SipMediaEncryption.NONE },
            action = { executions++ },
        )
        // cancelEncryptionHold after posting: even a runnable already
        // dequeued by the handler must not execute (cancel removes the
        // callbacks; this token covers the dequeued window).
        termination.cancel()
        termination.run()
        assertEquals(0, executions)
    }

    @Test
    fun postedTerminationExecutesExactlyOnceWhenStillMismatched() {
        var executions = 0
        val termination = DeferredEncryptionTermination(
            requiredNow = { SipMediaEncryption.SRTP },
            negotiatedNow = { SipMediaEncryption.NONE },
            action = { executions++ },
        )
        termination.run()
        termination.run()
        assertEquals(1, executions)
    }

    @Test
    fun postedTerminationRedecidesWithFreshParams() {
        fun shouldExecute(
            required: SipMediaEncryption?,
            negotiatedNow: SipMediaEncryption,
            holdCancelled: Boolean = false,
            alreadyExecuted: Boolean = false,
        ) = EncryptionConfirmationPolicy.shouldExecutePostedTermination(
            required = required,
            negotiatedNow = negotiatedNow,
            holdCancelled = holdCancelled,
            alreadyExecuted = alreadyExecuted,
        )
        // Fresh Forward (exact match, or nothing required) suppresses.
        assertFalse(shouldExecute(SipMediaEncryption.SRTP, SipMediaEncryption.SRTP))
        assertFalse(shouldExecute(null, SipMediaEncryption.NONE))
        assertFalse(shouldExecute(null, SipMediaEncryption.SRTP))
        // Still mismatched at execution executes: NONE and wrong mode.
        assertTrue(shouldExecute(SipMediaEncryption.SRTP, SipMediaEncryption.NONE))
        assertTrue(shouldExecute(SipMediaEncryption.SRTP, SipMediaEncryption.DTLS))
        // Cancelled hold or already executed suppresses regardless.
        assertFalse(shouldExecute(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, holdCancelled = true))
        assertFalse(shouldExecute(SipMediaEncryption.SRTP, SipMediaEncryption.NONE, alreadyExecuted = true))
    }

    @Test
    fun notRequiredForwardsEveryNegotiatedModeWhileUnsettled() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionConfirmationPolicy.Decision.Forward,
                confirm(null, negotiated, settled = false, firstMismatchAtMs = null, nowMs = 1_000L),
            )
            assertEquals(
                "negotiated=$negotiated settled",
                EncryptionConfirmationPolicy.Decision.Forward,
                confirm(null, negotiated, settled = true, firstMismatchAtMs = 1_000L, nowMs = 9_000L),
            )
        }
    }

    @Test
    fun requiredLineRefusesEveryOfferInAnotherMode() {
        // RFC 3261 section 13.3.1.3: refuse before answering, not after.
        assertTrue(EncryptionGuard.refusesOffer(SipMediaEncryption.SRTP, SipMediaEncryption.NONE))
        assertTrue(EncryptionGuard.refusesOffer(SipMediaEncryption.SRTP, SipMediaEncryption.DTLS))
        assertFalse(EncryptionGuard.refusesOffer(SipMediaEncryption.SRTP, SipMediaEncryption.SRTP))
    }

    @Test
    fun optionalLineAndUnknownOfferAreNotRefused() {
        for (offered in SipMediaEncryption.entries) {
            assertFalse("offered=$offered", EncryptionGuard.refusesOffer(null, offered))
        }
        assertFalse(EncryptionGuard.refusesOffer(SipMediaEncryption.SRTP, null))
    }
}
