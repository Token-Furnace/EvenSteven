package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #833 slice b: decision-table unit tests for [isFailureClass].
 *
 * Every row maps to a control evidence row from s25-833-failstates.md and
 * s25-833-pbxcases.md (rows F1-F4, 621-624, 628, dental ..3072) and to the
 * slice c classifyEnded outgoing failed computation:
 *   failed = peerFinalResponse(3xx-6xx && !locallyEnded)
 *          || mediaLost (telecomCode ERROR)
 *          || noFinalResponse (provisionalOnly && !locallyEnded)
 *          || telecomFailure (ERROR || BUSY)  // slice-c-strict; REJECTED(6) is our own decline
 *
 * Pure JVM test: no Android framework, no emulator, no calls.
 */
class CauseChainFailureGateTest {

    // ---------- builders ----------

    private fun chain(
        telecomCode: Int = 0,
        sipStatus: Int? = null,
        sipReasonCause: Int? = null,
        sipReasonProtocol: String? = null,
        provisionalOnly: Boolean = false,
        classKey: String? = null,
        isIncoming: Boolean = false,
        neverConnected: Boolean = false,
        telephonyCause: Int? = null,
        telephonyCauseDefaulted: Boolean = false,
        preciseCause: Int? = null,
        preciseCauseDefaulted: Boolean = false,
        imsCode: Int? = null,
        imsExtra: Int? = null,
    ): CauseChain = CauseChain(
        telecomCode = telecomCode,
        sipStatus = sipStatus,
        sipReasonCause = sipReasonCause,
        sipReasonProtocol = sipReasonProtocol,
        provisionalOnly = provisionalOnly,
        classKey = classKey,
        isIncoming = isIncoming,
        neverConnected = neverConnected,
        telephonyCause = telephonyCause,
        telephonyCauseDefaulted = telephonyCauseDefaulted,
        preciseCause = preciseCause,
        preciseCauseDefaulted = preciseCauseDefaulted,
        imsCode = imsCode,
        imsExtra = imsExtra,
    )

    private fun gate(chain: CauseChain): Boolean = isFailureClass(chain)

    // ---------- null is total ----------

    @Test
    fun nullChainIsNotFailure() {
        assertFalse("null chain must not show", gate(CauseChain()))
        assertFalse("explicit null chain must not show", isFailureClass(null))
    }

    // ---------- never-show rows ----------

    @Test
    fun normalEndRemoteAfterAnswerIsNotFailure() {
        // 628 far-end hangup after answer: REMOTE empty TC36, answered then remote BYE.
        // sipStatus = 200 (the answer), telecomCode = REMOTE(3).
        assertFalse("628 normal-end REMOTE after answer -> no dialog",
            gate(chain(telecomCode = 3, sipStatus = 200)))
    }

    @Test
    fun answeredInterceptRemoteNormalShortCallIsNotFailure() {
        // F2/F3: 200 OK answered then remote BYE, intercept recording, REMOTE NORMAL.
        assertFalse("F2/F3 answered-intercept REMOTE NORMAL -> no dialog",
            gate(chain(telecomCode = 3, sipStatus = 200)))
    }

    @Test
    fun userCancelLocalIsNotFailure() {
        // F4 user hangup after answer: LOCAL(2). 621 hangup LOCAL empty.
        assertFalse("F4/621 user-cancel LOCAL -> no dialog",
            gate(chain(telecomCode = 2)))
    }

    // ---------- always-show rows ----------

    @Test
    fun sip486BusyPeerFinalShows() {
        // 622 busy: SIP 486, telecomCode REMOTE(3), not locally ended -> show.
        assertTrue("622 SIP 486 peer-final -> show dialog",
            gate(chain(telecomCode = 3, sipStatus = 486)))
    }

    @Test
    fun sip603DeclineShows() {
        // 623 decline: SIP 603 -> show.
        assertTrue("623 SIP 603 decline -> show dialog",
            gate(chain(telecomCode = 3, sipStatus = 603)))
    }

    @Test
    fun sip480UnavailableShows() {
        // 624 unavailable: SIP 480 -> show.
        assertTrue("624 SIP 480 unavailable -> show dialog",
            gate(chain(telecomCode = 3, sipStatus = 480)))
    }

    @Test
    fun telecomBusyShows() {
        // F1 SIM busy: Telecom BUSY(7) "Line busy." -> show (even with empty label).
        assertTrue("F1 Telecom BUSY -> show dialog",
            gate(chain(telecomCode = 7)))
    }

    @Test
    fun telecomErrorShows() {
        // dental control ..3072: Telecom ERROR(1) empty label -> show.
        assertTrue("dental Telecom ERROR empty label -> show dialog",
            gate(chain(telecomCode = 1)))
    }

    @Test
    fun telecomRejectedAloneIsNotFailure() {
        // REJECTED(6) is our own decline (locally-ended per UCC :3075); an
        // incoming-call decline publishes CauseChain(telecomCode=REJECTED(6))
        // via onReject -> declineSipCall -> requestSipEnd(REJECTED) ->
        // markDisconnected(REJECTED) and must show NO failure message (user
        // cancel). Slice-c-strict show class is ERROR||BUSY only.
        assertFalse("Telecom REJECTED(6) alone -> no dialog (incoming decline)",
            gate(chain(telecomCode = 6)))
    }

    @Test
    fun mediaLostErrorShows() {
        // media-lost Connection lost end: Telecom ERROR media-loss -> telecomCode ERROR(1).
        assertTrue("media-loss ERROR end -> show dialog",
            gate(chain(telecomCode = 1)))
    }

    @Test
    fun provisionalOnlyTimeoutClassShows() {
        // no-final timeout class published by svc-e: provisionalOnly == true / classKey noFinal-*.
        assertTrue("provisionalOnly timeout -> show dialog",
            gate(chain(provisionalOnly = true)))
        assertTrue("classKey noFinal-180ringing -> show dialog",
            gate(chain(classKey = "noFinal-180ringing")))
        assertTrue("classKey noFinal-100only -> show dialog",
            gate(chain(classKey = "noFinal-100only")))
    }

    // ---------- locally-ended suppression of peer final ----------

    @Test
    fun peerFinalSuppressedWhenLocallyEndedLocal() {
        // LOCAL(2) with a peer 486: locally ended, so peer-final suppressed;
        // LOCAL not in telecom failure class -> no show.
        assertFalse("LOCAL(2) suppresses peer-final 486 -> no dialog",
            gate(chain(telecomCode = 2, sipStatus = 486)))
    }

    @Test
    fun peerFinalSuppressedWhenLocallyEndedRejected() {
        // REJECTED(6) is locally ended per UCC: clause 1 (peer final) is
        // suppressed, and REJECTED(6) is not in the slice-c-strict show class
        // (ERROR||BUSY) -> no show for our own decline even racing a peer 486.
        assertFalse("REJECTED(6) locally-ended suppresses peer-final 486 -> no dialog",
            gate(chain(telecomCode = 6, sipStatus = 486)))
    }

    @Test
    fun locallyEndedSuppressesNoFinalClause() {
        // Slice-c-strict mirror: noFinalResponse requires !locallyEnded. A
        // user-cancel LOCAL chain carrying provisionalOnly/classKey shows
        // nothing (acceptance: user cancel no failure message); svc-e no-final
        // chains carry telecomCode UNKNOWN(0) -> locallyEnded=false -> show.
        assertFalse("LOCAL(2) + provisionalOnly -> no dialog",
            gate(chain(telecomCode = 2, provisionalOnly = true)))
        assertFalse("LOCAL(2) + classKey noFinal-* -> no dialog",
            gate(chain(telecomCode = 2, classKey = "noFinal-100only")))
        assertFalse("REJECTED(6) + provisionalOnly -> no dialog (own decline)",
            gate(chain(telecomCode = 6, provisionalOnly = true)))
        assertTrue("UNKNOWN(0) no-final chain still shows",
            gate(chain(telecomCode = 0, provisionalOnly = true)))
    }

    // ---------- debug-view text must not drive classification ----------

    // ---------- B2: outgoing failed attempts (review repair) ----------

    @Test
    fun incomingNeverShowsEvenForFailureCodes() {
        // #833: no message for incoming calls, whatever the codes say.
        assertFalse("incoming SIP 603 decline -> no dialog",
            gate(chain(telecomCode = 3, sipStatus = 603, isIncoming = true)))
        assertFalse("incoming ERROR -> no dialog",
            gate(chain(telecomCode = 1, isIncoming = true)))
        assertFalse("incoming never-connected MISSED -> no dialog",
            gate(chain(telecomCode = 5, isIncoming = true, neverConnected = true)))
    }

    @Test
    fun outgoingNeverConnectedShowsForEveryRemainingTelecomCode() {
        // B2 clause: placed, never connected, not locally ended = failed
        // outgoing attempt (busy/no-answer/declined/unavailable/refused/
        // unknown), whatever code the platform lands on.
        for (code in listOf(0, 3, 5, 7, 8, 9)) {
            assertTrue("outgoing neverConnected telecomCode=$code -> show",
                gate(chain(telecomCode = code, neverConnected = true)))
        }
        // Answered (neverConnected=false) REMOTE hangup stays silent (628).
        assertFalse("answered outgoing REMOTE -> no dialog",
            gate(chain(telecomCode = 3, neverConnected = false)))
        // User-cancelled never-connected attempt stays silent.
        assertFalse("outgoing neverConnected LOCAL (user cancel) -> no dialog",
            gate(chain(telecomCode = 2, neverConnected = true)))
        // SIM call cancelled before it was placed, also with real Telephony
        // numbers (AOSP DisconnectCause.OUTGOING_CANCELED = 44).
        assertFalse("outgoing CANCELED (user cancel) -> no dialog",
            gate(chain(telecomCode = 4, neverConnected = true, telephonyCause = 44)))
        assertFalse("outgoing neverConnected REJECTED (own decline) -> no dialog",
            gate(chain(telecomCode = 6, neverConnected = true)))
    }

    @Test
    fun realNumericTelephonyOrImsCauseQualifies_rejectedWhenDefaultedOrRemote() {
        // Precise cause present and not the ctor default (65535 flagged):
        // a real platform cause even when telecomCode is generic OTHER.
        assertTrue("OTHER + real preciseCause -> show",
            gate(chain(telecomCode = 9, preciseCause = 1)))
        assertTrue("UNKNOWN + real imsCode -> show",
            gate(chain(telecomCode = 0, imsCode = 500)))
        // The AOSP ctor-default shape must not qualify on its own.
        assertFalse("OTHER + defaulted preciseCause 65535 -> no dialog",
            gate(chain(telecomCode = 9, preciseCause = 65535, preciseCauseDefaulted = true)))
        assertFalse("UNKNOWN + defaulted telephonyCause 36 -> no dialog",
            gate(chain(telecomCode = 0, telephonyCause = 36, telephonyCauseDefaulted = true)))
        // REMOTE is the normal answered far-end hangup code: a precise
        // cause attached to it after answer never shows (clause 4 covers
        // the pre-connect REMOTE decline via neverConnected).
        assertFalse("answered REMOTE + real preciseCause -> no dialog",
            gate(chain(telecomCode = 3, preciseCause = 1)))
        assertTrue("neverConnected REMOTE + real preciseCause -> show (clause 4)",
            gate(chain(telecomCode = 3, preciseCause = 1, neverConnected = true)))
    }

    @Test
    fun q850CauseAloneIsNotSipFinal_sipProtocolCauseIs() {
        // RFC 3326 §2 / RFC 3398 §7.2.4.1: Q.850 cause=34 is a PSTN cause
        // value, not a SIP final status code; SIP-protocol cause=486 is one.
        assertFalse("Q.850 cause=34 alone -> no dialog",
            gate(chain(telecomCode = 3, sipReasonCause = 34, sipReasonProtocol = "Q.850")))
        assertTrue("SIP cause=486 alone -> show",
            gate(chain(telecomCode = 3, sipReasonCause = 486, sipReasonProtocol = "SIP")))
        // With a peer final SIP status the Q.850 cause rides along (clause 1
        // via sipStatus) - the small line shows it; the gate needs no Q.850.
        assertTrue("SIP 503 + Q.850 cause=34 -> show via sipStatus",
            gate(chain(telecomCode = 3, sipStatus = 503, sipReasonCause = 34, sipReasonProtocol = "Q.850")))
    }

    @Test
    fun debugViewTextNeverDrivesClassification() {
        // A non-blank telecomLabel "Line busy." with telecomCode UNKNOWN(0) and
        // no other failure signal must NOT show: labels are debug-view only.
        assertFalse("debug label alone, telecomCode UNKNOWN -> no dialog",
            gate(chain(telecomCode = 0).copy(telecomLabel = "Line busy.")))
        // Conversely telecomCode BUSY(7) shows even with an empty/null label.
        assertTrue("BUSY(7) with null label -> show dialog",
            gate(chain(telecomCode = 7, sipStatus = null).copy(telecomLabel = null)))
    }

    // ---------- the unread failure (pendingFailureAfter) ----------

    @Test
    fun callEndsThatAreNoFailureLeaveAnUnreadFailureAlone() {
        val busy = chain(telecomCode = 3, sipStatus = 486, neverConnected = true)
        val ends = mapOf(
            "far end hung up after answer" to chain(telecomCode = 3),
            "our own hangup" to chain(telecomCode = 2),
            "cancelled before it was placed" to chain(telecomCode = 4, neverConnected = true),
            "missed incoming" to chain(telecomCode = 5, isIncoming = true, neverConnected = true),
            "declined incoming" to chain(telecomCode = 6, isIncoming = true, neverConnected = true),
        )
        ends.forEach { (name, end) ->
            assertSame(name, busy, pendingFailureAfter(busy, end))
            assertNull("$name, nothing unread", pendingFailureAfter(null, end))
        }
    }

    @Test
    fun aNewFailureReplacesTheUnreadOne() {
        val busy = chain(telecomCode = 3, sipStatus = 486, neverConnected = true)
        val timeout = chain(provisionalOnly = true, classKey = "noFinal-ringing", neverConnected = true)
        assertSame(busy, pendingFailureAfter(null, busy))
        assertSame(timeout, pendingFailureAfter(busy, timeout))
    }
}
