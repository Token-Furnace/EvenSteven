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
internal object EncryptionGuard {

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
