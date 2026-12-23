package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption

/**
 * Pure per-call media-encryption policy (issue #50, F1).
 *
 * Android-free so the semantics are unit-testable without a running engine.
 * A call pins the [SipMediaEncryption] required at call creation; every later
 * negotiation is checked against that pin with an exact-mode match (the
 * baresip precedent: an encrypted-but-different mode is still a mismatch).
 *
 * Callers own all logging and termination plumbing; this object only decides.
 */
object EncryptionGuard {

    enum class Decision {
        Forward,
        Terminate,
    }

    /**
     * The mode a call must negotiate, or null when no mode is required.
     *
     * Mandatory applies only to an actual encryption mode: a mandatory flag
     * combined with [SipMediaEncryption.NONE] yields null, never NONE itself
     * (pinning NONE would invert the policy and require clear media).
     */
    fun requiredEncryption(
        mode: SipMediaEncryption,
        mandatory: Boolean,
    ): SipMediaEncryption? = mode.takeIf { mandatory && it != SipMediaEncryption.NONE }

    /**
     * True when an SDP offer must be refused before it is answered, so that no
     * media stream is ever opened for it (issue #50).
     *
     * RFC 3264 section 6.1: the transport protocol of an answered stream must
     * match the offer, so an `RTP/AVP` offer can only be answered in the
     * clear. RFC 3261 section
     * 13.3.1.3: an INVITE whose session description is not acceptable is
     * refused with 488 (Not Acceptable Here).
     *
     * [offered] is null when the engine cannot tell (no SDP in the INVITE, or a
     * mode it does not report); such a call stays with [decide] after answer.
     */
    fun refusesOffer(
        required: SipMediaEncryption?,
        offered: SipMediaEncryption?,
    ): Boolean = required != null && offered != null && offered != required

    /** `tier` of `onIncomingRejected` for a call refused by [refusesOffer]. */
    const val REJECTED_UNPROTECTED_OFFER = "unprotected-offer"

    /**
     * Forward when nothing is required or the negotiated mode matches the pin
     * exactly; terminate on every other combination.
     */
    fun decide(
        required: SipMediaEncryption?,
        negotiated: SipMediaEncryption,
    ): Decision = when {
        required == null -> Decision.Forward
        negotiated == required -> Decision.Forward
        else -> Decision.Terminate
    }
}
