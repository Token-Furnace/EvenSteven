package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption

/**
 * One posted deferred mandatory-encryption termination (issue #46).
 *
 * The Terminate decision is never executed inline in a core callback; the
 * caller posts this runnable on the main handler and tracks it per call
 * key, cancelling it (removeCallbacks + [cancel]) when the encryption
 * hold clears. Fresh required/negotiated params are supplied at execution
 * time via [requiredNow]/[negotiatedNow] and re-decided through
 * [EncryptionConfirmationPolicy.shouldExecutePostedTermination], so a
 * negotiation that settles to Forward after posting suppresses the
 * termination instead of hanging up a now-protected call.
 *
 * Android-free: the caller owns Handler posting/cancellation plumbing and
 * the end-text/hangup action; this holder only owns the cancelled/executed
 * once-only state. [run] holds the monitor across the re-decision and
 * [action] so a racing [cancel] linearizes either before it (suppressed)
 * or after it completes; the action's own finishCall re-enters [cancel]
 * on the same thread, which is monitor-reentrant.
 */
internal class DeferredEncryptionTermination(
    private val requiredNow: () -> SipMediaEncryption?,
    private val negotiatedNow: () -> SipMediaEncryption,
    private val action: () -> Unit,
) : Runnable {

    private var cancelled = false
    private var executed = false

    fun cancel() {
        synchronized(this) {
            cancelled = true
        }
    }

    override fun run() {
        synchronized(this) {
            if (!EncryptionConfirmationPolicy.shouldExecutePostedTermination(
                    required = requiredNow(),
                    negotiatedNow = negotiatedNow(),
                    holdCancelled = cancelled,
                    alreadyExecuted = executed,
                )
            ) {
                return
            }
            executed = true
            action()
        }
    }
}
