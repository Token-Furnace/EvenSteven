package org.evensteven.phone.model

/** What the "UNENCRYPTED CALL" banner has to say about a SIP call (issue #50). */
enum class CallProtection {
    PROTECTED,

    /** SIP ran over TLS, but the audio is plain RTP or not negotiated yet. */
    CALL_UNENCRYPTED,

    /**
     * SIP did not run over TLS. SRTP does not help then: RFC 4568 section 7
     * requires that the SDP carrying the media keys is itself protected, and
     * here anyone who could read the SIP messages also has the keys.
     */
    SIP_AND_CALL_UNENCRYPTED,
}

/**
 * Judged from what this call negotiated, never from what the line asks for.
 * Unknown counts as unencrypted. Null for a SIM call, which has no banner.
 */
val UnifiedCallInfo.protection: CallProtection?
    get() = when {
        transportType != CallTransportType.SIP -> null
        !signalingEncrypted -> CallProtection.SIP_AND_CALL_UNENCRYPTED
        mediaEncryption == SipMediaEncryption.NONE -> CallProtection.CALL_UNENCRYPTED
        else -> CallProtection.PROTECTED
    }
