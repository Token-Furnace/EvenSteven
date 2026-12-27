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
    ScreeningDecision.AllowRing, ScreeningDecision.Abandon -> SipIncomingStep.Publish(null)
    // Texts-only Warn decision: calls never produce it; delivery stays normal.
    is ScreeningDecision.AllowWarn -> SipIncomingStep.Publish(null)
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
 *
 * #827: a SIM call that is only ringing does not hold SIP either. The SIP call
 * stays live (with the call-waiting tone) while it rings, so its ring, reject
 * or give-up must not arm the auto-resume: SIP was never held for it. Only an
 * answered/engaged SIM call counts, and its end resumes SIP as before.
 */
internal fun cellularCallHoldingSip(primary: UnifiedCallInfo?): UnifiedCallInfo? =
    primary?.takeUnless {
        it.ringsQuietly || it.phase == CallPhase.INCOMING || it.phase == CallPhase.RINGING
    }

/**
 * #827: true when a SIM call moved from ringing to answered between snapshots.
 * Covers answers that bypass the app's own answer dispatch (Bluetooth headset,
 * watch, system UI): the active SIP call is held at that moment, and only then.
 * A ringing call that is still ringing, or an already-active one, is not a new
 * answer. Telecom maps STATE_RINGING to [CallPhase.INCOMING]; RINGING is kept
 * for symmetry with the other ringing-phase checks.
 */
internal fun isCellularAnswerTransition(previousPhase: CallPhase?, phase: CallPhase?): Boolean =
    phase == CallPhase.ACTIVE &&
        (previousPhase == CallPhase.INCOMING || previousPhase == CallPhase.RINGING)

/**
 * #827/#1355: a Telecom-requested SIP hold ([VoipConnection.onHold]) that
 * arrives while the SIM call is only ringing. Telecom may ask the SIP
 * connection to hold when another call appears; while the SIM call merely
 * rings, SIP must stay live both ways, so the engine is NOT held. Instead the
 * hold is parked: [UnifiedCallCoordinator.setSipHold] reports STATE_HELD to
 * Telecom immediately (so it can answer the SIM) and applies the real engine
 * hold only once the SIM is actually answered (snapshot ringing->ACTIVE). If
 * the SIM ends unanswered / is replaced, or Telecom asks to unhold while
 * parked, the park is cleared and Telecom is told ACTIVE again. App/user
 * holds (telecomRequested = false) and resumes are never refused here.
 */
internal fun isTelecomHoldWhileSimRinging(
    telecomRequested: Boolean,
    hold: Boolean,
    cellularPhase: CallPhase?,
): Boolean =
    telecomRequested && hold &&
        (cellularPhase == CallPhase.INCOMING || cellularPhase == CallPhase.RINGING)

internal val UnifiedCallInfo.usesScreeningTone: Boolean get() = ringingAction == CallAction.TONE

/** Why a call that ended as [direction] did not ring, for its history row. */
internal fun UnifiedCallInfo.silencedReason(direction: CallDirection): RejectReason? =
    if (direction == CallDirection.MISSED && screenedSilent) {
        RejectReason.entries.firstOrNull { it.name == screening?.reason }
    } else {
        null
    }
