package org.evensteven.phone.service

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.ScreeningNote
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningDecision

/** What the app does with an incoming SIP call after screening. */
internal sealed interface SipIncomingStep {
    /** Show the call; [note] says how quietly and with which warning. */
    data class Publish(val note: ScreeningNote?) : SipIncomingStep

    /** Leave the call unanswered and show nothing, so the caller reaches voicemail. */
    data class LeaveUnanswered(val reason: RejectReason) : SipIncomingStep

    data class Refuse(val reason: RejectReason) : SipIncomingStep
}

/** [quietCallRings]: a silenced SIP call rings already; only one unanswered SIP call is held. */
internal fun sipIncomingStep(
    decision: ScreeningDecision,
    quietCallRings: Boolean = false,
): SipIncomingStep = when (decision) {
    is ScreeningDecision.Reject -> SipIncomingStep.Refuse(decision.reason)
    is ScreeningDecision.SilentReject -> SipIncomingStep.Refuse(decision.reason)
    is ScreeningDecision.Apply ->
        if (decision.action == CallAction.SILENT || quietCallRings && decision.action.isSilent) {
            SipIncomingStep.LeaveUnanswered(decision.reason)
        } else {
            SipIncomingStep.Publish(decision.note)
        }
    ScreeningDecision.AllowRing, ScreeningDecision.Abandon, is ScreeningDecision.AllowWarn -> SipIncomingStep.Publish(null)
}

internal val ScreeningDecision.note: ScreeningNote?
    get() = (this as? ScreeningDecision.Apply)?.let { ScreeningNote(it.action.key, it.reason.name) }

private val UnifiedCallInfo.ringingAction: CallAction?
    get() = if (isIncoming && phase == CallPhase.INCOMING) CallAction.of(screening?.action) else null

/** Rings without tone, vibration, glyph or full screen; only the notification shows it. */
internal val UnifiedCallInfo.ringsQuietly: Boolean get() = ringingAction?.isSilent == true

/** Rings for the user to hear. */
internal val UnifiedCallInfo.ringsAloud: Boolean
    get() = isIncoming && phase == CallPhase.INCOMING && !ringsQuietly

/** Screening silenced this call when it came in; still true after it was answered or ended. */
internal val UnifiedCallInfo.screenedSilent: Boolean
    get() = CallAction.of(screening?.action)?.isSilent == true

/** The SIM call to hold before a SIP dial. One that rings unheard cannot be held. */
internal fun cellularCallToHold(primary: UnifiedCallInfo?): UnifiedCallInfo? =
    primary?.takeUnless { it.phase == CallPhase.ON_HOLD || it.ringsQuietly }

/**
 * The SIM call that may be the reason SIP is on hold. One that rings unheard never
 * is: SIP resumes beside it, and its end does not resume what the user held.
 */
internal fun cellularCallHoldingSip(primary: UnifiedCallInfo?): UnifiedCallInfo? =
    primary?.takeUnless { it.ringsQuietly }

internal val UnifiedCallInfo.usesScreeningTone: Boolean get() = ringingAction == CallAction.TONE

/** Why a call that ended as [direction] did not ring, for its history row. */
internal fun UnifiedCallInfo.silencedReason(direction: CallDirection): RejectReason? =
    if (direction == CallDirection.MISSED && screenedSilent) {
        RejectReason.entries.firstOrNull { it.name == screening?.reason }
    } else {
        null
    }
