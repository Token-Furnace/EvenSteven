package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.ui.dialpad.LineAvailability
import org.evensteven.phone.ui.dialpad.LineUnavailableCause
import org.evensteven.phone.ui.dialpad.dialpadDualAvailability
import org.evensteven.phone.ui.dialpad.dialpadDualCallButtonState
import org.evensteven.phone.ui.dialpad.dialpadIsEmergency
import org.evensteven.phone.ui.dialpad.dialpadReasonFor
import org.evensteven.phone.ui.dialpad.sipLineAvailability
import org.evensteven.phone.ui.dialpad.simLineAvailability

/**
 * #750 contacts-card voice-grey rule: the pure enablement/reason source for the
 * card's call targets, built from the SAME DialpadDecision functions the dialpad
 * uses (no Compose/Android here, so the rule is unit-testable).
 *
 * Default call (no explicit line): the dual-mode rule decides whether any
 * transport can place the call; a SIP-looking number only counts SIP. An
 * emergency number is not greyed by line state (the router still refuses with a
 * visible reason if nothing can place it). A blank number has no line to blame,
 * so it is grey with a null reason.
 *
 * Per-line rows (SIM/SIP) use the line's own availability (`simLineAvailability`
 * / `sipLineAvailability`, with `resolveLegacy` for a legacy SIM id), so an
 * offline/absent/unregistered line is grey with its cause.
 */
data class DefaultCallAvailability(
    val enabled: Boolean,
    val reason: LineAvailability?
)

object ContactCardAvailability {

    /** One line row's state, resolved through the pure dialpad line rules. */
    fun line(lines: AvailableLinesSnapshot, lineId: CallLineId): LineAvailability = when (lineId) {
        is CallLineId.Sim -> lines.findSim(lineId)?.let { sim -> simLineAvailability(sim) }
            ?: LineAvailability(false, LineUnavailableCause.SIM_ABSENT, "")
        is CallLineId.Sip -> lines.findSip(lineId)?.let { sip -> sipLineAvailability(sip) }
            ?: LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, "")
        is CallLineId.LegacySim -> resolveLegacy(lineId, lines.sims.map { it.id })
            ?.let { resolved -> lines.findSim(resolved) }
            ?.let { sim -> simLineAvailability(sim) }
            ?: LineAvailability(false, LineUnavailableCause.SIM_ABSENT, "")
    }

    /** The default (no explicit line) call's enablement and grey reason. */
    fun defaultCall(
        number: String,
        lines: AvailableLinesSnapshot,
        emergencyDetector: EmergencyNumberDetector
    ): DefaultCallAvailability {
        if (number.isBlank()) return DefaultCallAvailability(enabled = false, reason = null)
        val isEmergency = dialpadIsEmergency(number, emergencyDetector)
        val isSipLike = SipTarget.looksLikeSipTarget(number)
        val state = dialpadDualCallButtonState(
            rawNumber = number,
            lines = lines,
            isSipLikeInput = isSipLike,
            isEmergencyNumber = isEmergency
        )
        if (state.canCallSim || state.canCallSip) {
            return DefaultCallAvailability(enabled = true, reason = null)
        }
        val reason = dialpadReasonFor(
            callButtonMode = DialpadCallButtonMode.SIM_AND_SIP,
            selectedLineId = null,
            selectedAvailability = null,
            dualAvailability = dialpadDualAvailability(lines),
            isSipLikeInput = isSipLike,
            isEmergencyNumber = isEmergency
        )
        return DefaultCallAvailability(enabled = false, reason = reason)
    }
}