package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo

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
 */
object MicNoticeDecisions {

    fun showsMicNotice(call: UnifiedCallInfo?, micGranted: Boolean): Boolean {
        if (micGranted) return false
        if (call == null || call.transportType != CallTransportType.SIP) return false
        if (call.phase != CallPhase.CONNECTING && call.phase != CallPhase.ACTIVE) return false
        if (call.isMuted) return false
        if (call.isOnHold) return false
        return true
    }
}
