package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.sip.MicReopenRefusal

/**
 * #1221: when a SIP call is answered/active without RECORD_AUDIO the far side
 * cannot hear us and nothing on screen says so. Pure gate for the in-call mic
 * notice: no permission API here (host-unit testable), the caller passes the
 * live [micGranted] verdict.
 *
 * Shows whenever the primary SIP call is answering/active (CONNECTING right
 * after answer, ACTIVE once connected) regardless of direction, while the
 * microphone permission is missing. Stays off while the call rings/dials/ends,
 * is held or shown held (isOnHold covers HELD, PENDING_RESUME's kept held
 * display, UNCERTAIN-shown-ON_HOLD and remote hold — a deliberate silence must
 * not warn), is muted by the user on purpose, or is not SIP. Cellular (SIM)
 * calls are the system's to handle (#1221 scope).
 *
 * PENDING_HOLD stays unheld while it awaits SIP confirmation, so the call is
 * still live during that window and the notice still warns there. UNCERTAIN
 * after an accepted-but-unconfirmed resume keeps phase ACTIVE
 * (SipCallTransitions.connected falls into ACTIVE for UNCERTAIN); the call is
 * live again there, so the notice shows when the mic is missing — only the
 * UNCERTAIN-shown-ON_HOLD display stays suppressed via isOnHold.
 *
 * #1221 reopen: [reopen] is the outcome of the mid-call-grant capture reopen
 * (null = no grant handling yet). #1249mic words: denied wording shows ONLY
 * while the permission is really denied — granted, the missing-mic card is off
 * even while the reopen is pending or the sound-count watch is unresolved (the
 * mic restarting after grant never keeps denied wording); a refused reopen or
 * a dead flow keeps an honest persisted state instead ([showsAllowedDeadNotice]).
 */
object MicNoticeDecisions {

    fun showsMicNotice(
        call: UnifiedCallInfo?,
        micGranted: Boolean,
        reopen: MicReopenOutcome? = null,
        flow: MicReopenFlow = MicReopenFlow.PROVEN
    ): Boolean {
        if (micGranted) {
            // #1249mic words: denied wording shows ONLY while the permission is
            // really denied — never while the mic restarts after a grant
            // (pending reopen / awaiting media / watch unresolved included).
            return false
        }
        if (call == null || call.transportType != CallTransportType.SIP) return false
        if (call.phase != CallPhase.CONNECTING && call.phase != CallPhase.ACTIVE) return false
        if (call.isMuted) return false
        if (call.isOnHold) return false
        return true
    }

    /**
     * #1221 reopen Option B: a refused reopen remains shown while the
     * sound-count watch is unresolved; retry expiry also shows it at DEAD.
     * Late counted sound can still
     * prove capture and clear the card. #1249mic words: the failure card shows
     * ONLY while no sound really goes out (soundAdvancing suppresses it) and
     * never when the only refusal reason is a call ended. Same placement
     * gates as the missing-mic notice (SIP CONNECTING/ACTIVE unheld unmuted);
     * the card renders with a More info button, no Allow button.
     */
    fun showsAllowedDeadNotice(
        call: UnifiedCallInfo?,
        micGranted: Boolean,
        reopen: MicReopenOutcome? = null,
        flow: MicReopenFlow = MicReopenFlow.PROVEN,
        refusal: MicReopenRefusal? = null,
        soundAdvancing: Boolean = false
    ): Boolean {
        // #1249mic words: the failure card may ONLY show when no sound really
        // goes out (blocker 1) and never when the only reason is a call ended.
        if (soundAdvancing) return false
        if (refusal == MicReopenRefusal.CALL_ENDED) return false
        if (!(micGranted && (reopen == MicReopenOutcome.REFUSED || flow == MicReopenFlow.DEAD))) return false
        // #1249mic3 stale-refusal: microphone sound counted after a refused
        // reopen record clears the stale warning (flow PROVEN) even though the
        // refusal outcome is stored — counted sound proves capture reopened;
        // genuine no-capture refusals stay UNRESOLVED/DEAD and keep the card.
        if (flow == MicReopenFlow.PROVEN) return false
        if (call == null || call.transportType != CallTransportType.SIP) return false
        if (call.phase != CallPhase.CONNECTING && call.phase != CallPhase.ACTIVE) return false
        if (call.isMuted) return false
        if (call.isOnHold) return false
        return true
    }
}
