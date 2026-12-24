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
 * [EncryptionGuard.decide] is the settled-snapshot guard (it has no time
 * or settled flag): it terminates on every mismatch, including NONE, and is
 * used by the baresip live path and by [shouldExecutePostedTermination] when
 * a posted runnable re-checks fresh params. This policy is the Linphone
 * live-path decision and adds two things the guard cannot express: a
 * pre-settlement grace window, and the #1212 distinction that a settled NONE
 * means different things for SRTP (SDP-known, terminate at once) and
 * DTLS/ZRTP (keys are exchanged on the media path after StreamsRunning, so
 * hold and let the grace re-check decide). At `Call.State.Connected` the
 * params may still report NONE while `acceptWithParams` is still on the
 * stack (VM136 evidence: the Connected callback arrived reentrantly inside
 * accept), so an unsettled NONE observation must hold, never
 * forward-as-protected and never terminate: the caller withholds the
 * encryption-confirmed event until a later observation settles.
 *
 * - Not required, or negotiated == required: [Decision.Forward]
 *   (caller clears any recorded first-mismatch timestamp).
 * - Negotiated is a non-NONE mode different from the pin: explicit
 *   mismatch, never params lag -> [Decision.Terminate] (even unsettled,
 *   #50).
 * - Negotiated NONE, required SRTP, settled: [Decision.Terminate] — the
 *   SDP proves the mode was never negotiated (#50).
 * - Negotiated NONE, required DTLS/ZRTP, settled: [Decision.Hold] until the
 *   mismatch has been sustained for at least [graceMs], then
 *   [Decision.Terminate] (#1212: the handshake is still pending).
 * - Negotiated NONE while unsettled: [Decision.Hold] while the mismatch is
 *   younger than [graceMs], [Decision.Terminate] once it has been sustained
 *   for at least [graceMs].
 */
object EncryptionConfirmationPolicy {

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
        // #1212: a settled NONE is ambiguous. SRTP is SDP-known, so NONE
        // there is a settled refusal and terminates at once. DTLS/ZRTP keys
        // are exchanged on the media path after StreamsRunning, so a settled
        // NONE is a pending handshake: fall through to the grace branch,
        // which holds on the first observation (no firstMismatchAtMs yet)
        // and terminates once the mismatch has been sustained for graceMs.
        // The engine's Hold branch records firstMismatchAtMs and
        // scheduleEncryptionSettle re-decides with settled = true, so the
        // elapsed check below is what terminates a never-confirming handshake.
        if (negotiated != SipMediaEncryption.NONE || (settled && required == SipMediaEncryption.SRTP)) {
            return Decision.Terminate
        }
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
