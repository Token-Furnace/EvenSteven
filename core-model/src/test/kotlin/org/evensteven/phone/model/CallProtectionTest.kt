package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallProtectionTest {
    private fun sip(
        tls: Boolean,
        media: SipMediaEncryption,
        phase: CallPhase = CallPhase.ACTIVE,
        earlyMedia: Boolean = false,
    ) = UnifiedCallInfo(
        callId = "c", transportType = CallTransportType.SIP, lineId = null, lineLabel = "",
        remoteNumber = "", remoteName = "", isIncoming = false, phase = phase,
        signalingEncrypted = tls, mediaEncryption = media, earlyMediaFlowing = earlyMedia,
    )

    @Test fun onlyTlsWithNegotiatedMediaEncryptionIsProtected() {
        SipMediaEncryption.entries.forEach { media ->
            val expected = if (media == SipMediaEncryption.NONE) {
                CallProtection.CALL_UNENCRYPTED
            } else {
                CallProtection.PROTECTED
            }
            assertEquals(expected, sip(tls = true, media = media).protection)
        }
    }

    @Test fun srtpWithoutTlsIsNotProtected() {
        SipMediaEncryption.entries.forEach { media ->
            assertEquals(CallProtection.SIP_AND_CALL_UNENCRYPTED, sip(tls = false, media = media).protection)
        }
    }

    @Test fun unknownCountsAsUnencrypted() {
        val call = UnifiedCallInfo("c", CallTransportType.SIP, null, "", "", "", isIncoming = false)
        assertEquals(CallProtection.SIP_AND_CALL_UNENCRYPTED, call.protection)
    }

    @Test fun beforeTheAnswerOnlyKnownPlainSipWarns() {
        listOf(CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING, CallPhase.CONNECTING).forEach { phase ->
            assertEquals(CallProtection.CHECKING, sip(true, SipMediaEncryption.NONE, phase).protection)
            assertEquals(
                CallProtection.SIP_AND_CALL_UNENCRYPTED,
                sip(false, SipMediaEncryption.NONE, phase).protection,
            )
        }
    }

    @Test fun earlyMediaBeforeTheAnswerReplacesCheckingWithTheNegotiatedOutcome() {
        listOf(CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING, CallPhase.CONNECTING).forEach { phase ->
            // plain far-end sound while ringing -> red UNENCRYPTED pre-answer
            assertEquals(
                CallProtection.CALL_UNENCRYPTED,
                sip(true, SipMediaEncryption.NONE, phase, earlyMedia = true).protection,
            )
            // protected far-end sound while ringing -> nothing
            SipMediaEncryption.entries.filter { it != SipMediaEncryption.NONE }.forEach { media ->
                assertEquals(
                    CallProtection.PROTECTED,
                    sip(true, media, phase, earlyMedia = true).protection,
                )
            }
            // SIP plain stays red while ringing with early media too
            assertEquals(
                CallProtection.SIP_AND_CALL_UNENCRYPTED,
                sip(false, SipMediaEncryption.NONE, phase, earlyMedia = true).protection,
            )
        }
    }

    @Test fun earlyMediaOnceAnsweredStillCountsUnknownAsUnencrypted() {
        listOf(CallPhase.ACTIVE, CallPhase.ON_HOLD).forEach { phase ->
            assertEquals(
                CallProtection.CALL_UNENCRYPTED,
                sip(true, SipMediaEncryption.NONE, phase, earlyMedia = true).protection,
            )
            assertEquals(
                CallProtection.PROTECTED,
                sip(true, SipMediaEncryption.SRTP, phase, earlyMedia = true).protection,
            )
        }
    }

    @Test fun aCallThatEndedUnansweredNeverWarnsButAnAnsweredOneDoes() {
        val ended = sip(true, SipMediaEncryption.NONE, CallPhase.ENDED)
        assertEquals(CallProtection.CHECKING, ended.protection)
        assertEquals(CallProtection.CALL_UNENCRYPTED, ended.copy(connectedAtMs = 5L).protection)
    }

    @Test fun aPlainCallOnHoldStillWarns() {
        assertEquals(
            CallProtection.CALL_UNENCRYPTED,
            sip(true, SipMediaEncryption.NONE, CallPhase.ON_HOLD).protection,
        )
    }

    @Test fun mergedCallIsAsGoodAsItsWorstLeg() {
        val merged = sip(true, SipMediaEncryption.SRTP).copy(
            isConference = true,
            conferenceLegs = listOf(ConferenceLeg("c"), ConferenceLeg("d")),
        )
        CallProtection.entries.forEach { other ->
            assertEquals(other, merged.copy(mergedLegProtection = other).protection)
        }
        val plain = merged.copy(mediaEncryption = SipMediaEncryption.NONE)
        assertEquals(
            CallProtection.CALL_UNENCRYPTED,
            plain.copy(mergedLegProtection = CallProtection.PROTECTED).protection,
        )
    }

    @Test fun anEndedOwnLegNoLongerCounts() {
        val merged = sip(true, SipMediaEncryption.NONE).copy(
            isConference = true,
            conferenceLegs = listOf(ConferenceLeg("c", ended = true), ConferenceLeg("d")),
            mergedLegProtection = CallProtection.PROTECTED,
        )
        assertEquals(CallProtection.PROTECTED, merged.protection)
    }

    @Test fun anotherCallThatIsNotMergedDoesNotCount() {
        val call = sip(true, SipMediaEncryption.SRTP)
            .copy(mergedLegProtection = CallProtection.SIP_AND_CALL_UNENCRYPTED)
        assertEquals(CallProtection.PROTECTED, call.protection)
    }

    @Test fun simCallHasNoBanner() {
        assertNull(UnifiedCallInfo("c", CallTransportType.CELLULAR, null, "", "", "", isIncoming = false).protection)
    }
}
