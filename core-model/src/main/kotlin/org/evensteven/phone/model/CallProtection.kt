package org.evensteven.phone.model

/**
 * What the security banner has to say about a SIP call (issue #50), from best
 * to worst: a merged call is only as good as its worst leg.
 */
enum class CallProtection {
    PROTECTED,

    /** SIP runs over TLS while unanswered, before any far-end media flows. */
    CHECKING,

    /** SIP ran over TLS, but the audio is plain RTP. */
    CALL_UNENCRYPTED,

    /**
     * SIP did not run over TLS. SRTP does not help then: RFC 4568 section 8.3
     * requires that the SDP carrying the media keys is itself protected, and
     * here anyone who could read the SIP messages also has the keys.
     */
    SIP_AND_CALL_UNENCRYPTED,
}

/**
 * Judged from what this call negotiated, never from what the line asks for.
 * Unknown counts as unencrypted once the call is up. Null for a SIM call,
 * which has no banner.
 */
val UnifiedCallInfo.protection: CallProtection?
    get() {
        if (transportType != CallTransportType.SIP) return null
        val otherLeg = mergedLegProtection.takeIf { isConference } ?: return ownProtection
        val ownLegEnded = conferenceLegs.any { it.callId == callId && it.ended }
        return if (ownLegEnded) otherLeg else maxOf(ownProtection, otherLeg)
    }

private val UnifiedCallInfo.ownProtection: CallProtection
    get() = when {
        !signalingEncrypted -> CallProtection.SIP_AND_CALL_UNENCRYPTED
        mediaEncryption != SipMediaEncryption.NONE -> CallProtection.PROTECTED
        // CHECKING only for the truly-unknown pre-media window: once
        // far-end media flows before the answer ([earlyMediaFlowing]) the
        // negotiated outcome replaces it (plain -> CALL_UNENCRYPTED,
        // protected -> PROTECTED above).
        phase !in ANSWERED && connectedAtMs == 0L && !earlyMediaFlowing -> CallProtection.CHECKING
        else -> CallProtection.CALL_UNENCRYPTED
    }

private val ANSWERED = setOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)
