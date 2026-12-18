package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption

/**
 * Pure settle policy for mandatory media encryption on the Linphone path
 * (issues #46/#50, mirroring the RelayTerminationPolicy grace discipline).
 *
 * Android-free and clock-free: [nowMs] is injected so the decision is
 * fully unit-testable. Callers own the per-call first-mismatch timestamp
 * and all termination/logging plumbing.
 *
 * [EncryptionGuard.decide] semantics are unchanged for settled
 * observations; this policy only adds the pre-settlement window. At
 * `Call.State.Connected` the negotiated params may still report NONE
 * while `acceptWithParams` is still on the stack (VM136 evidence: the
 * Connected callback arrived reentrantly inside accept), so an
 * unsettled NONE observation must hold, never forward-as-protected and
 * never terminate: the caller withholds the encryption-confirmed event
 * until a later observation settles.
 *
 * - Not required, or negotiated == required: [Decision.Forward]
 *   (caller clears any recorded first-mismatch timestamp).
 * - Negotiated is a non-NONE mode different from the pin: explicit
 *   mismatch, never params lag -> [Decision.Terminate].
 * - Negotiated NONE while settled: [Decision.Terminate] (mandatory
 *   clear media is a settled refusal, #50).
 * - Negotiated NONE while unsettled: [Decision.Hold] while the
 *   mismatch is younger than [graceMs], [Decision.Terminate] once it
 *   has been sustained for at least [graceMs].
 */
internal object EncryptionConfirmationPolicy {

    enum class Decision {
        Forward,
        Terminate,
        Hold,
    }

    fun decide(
        required: SipMediaEncryption?,
        negotiated: SipMediaEncryption,
        settled: Boolean,
        firstMismatchAtMs: Long?,
        nowMs: Long,
        graceMs: Long = 3_000L,
    ): Decision {
        if (required == null) return Decision.Forward
        if (negotiated == required) return Decision.Forward
        if (negotiated != SipMediaEncryption.NONE || settled) return Decision.Terminate
        val firstSeen = firstMismatchAtMs ?: return Decision.Hold
        return if (nowMs - firstSeen >= graceMs) {
            Decision.Terminate
        } else {
            Decision.Hold
        }
    }

    /**
     * Re-decision for an already-posted deferred termination at the
     * moment its runnable executes. The callback that posted it has
     * returned, so the fresh params are a settled snapshot:
     * [EncryptionGuard.decide] semantics (#50) re-applied to them.
     * Execute only when still mismatched; a hold cancelled after
     * posting (Forward settled first) or an already-executed posting
     * suppresses. Callers keep their endedKeys/identity checks.
     */
    fun shouldExecutePostedTermination(
        required: SipMediaEncryption?,
        negotiatedNow: SipMediaEncryption,
        holdCancelled: Boolean,
        alreadyExecuted: Boolean,
    ): Boolean {
        if (holdCancelled || alreadyExecuted) return false
        return EncryptionGuard.decide(required, negotiatedNow) ==
            EncryptionGuard.Decision.Terminate
    }
}
