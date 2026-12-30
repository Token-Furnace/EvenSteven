package org.evensteven.phone.service

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.incomingSpamWarning
import org.evensteven.phone.model.protection

/**
 * Pure composition of cellular + SIP calls into a unified call state.
 *
 * #59 fix-4: a same-account second SIP leg is surfaced by the coordinator via the existing
 * [UnifiedCallState.secondaryCall] channel (as [SecondaryCallInfo]) only when no other secondary
 * is already occupying that slot. No UI/model schema change required. If a future multi-party UI
 * needs per-leg controls beyond the single secondary slot, that surfacing is deferred.
 */
object UnifiedCallComposer {

    /**
     * An incoming SIP call outranks a non-incoming cellular primary; otherwise
     * cellular wins, EXCEPT (#449) when exactly one leg is held: the ACTIVE leg
     * must be primary so the next Swap targets the other leg. Equal hold states
     * keep the pre-#449 order. A call that rings quietly is never primary over
     * a call that does not.
     *
     * #827: a ringing SIM call beside an active SIP call does not take the
     * screen: SIP stays primary and the SIM call is the secondary, shown as
     * the call-waiting card over the live call. Answering it from there parks
     * SIP (coordinator answer dispatch); rejecting it, or the caller giving
     * up, leaves the SIP screen untouched. A SIP call that is not yet active
     * (dialing/connecting) or already held keeps today's composition.
     */
    fun compose(
        cellPrimary: UnifiedCallInfo?,
        cellSecondary: SecondaryCallInfo?,
        sipCall: UnifiedCallInfo?,
        // #1050: callId of the ringing leg the user flipped to front via
        // Swap; honored only by the both-ringing rule below.
        ringingFrontCallId: String? = null
    ): UnifiedCallState = when {
        cellPrimary != null && sipCall != null -> {
            when {
                cellPrimary.ringsQuietly && !sipCall.ringsQuietly ->
                    UnifiedCallState(primaryCall = sipCall, secondaryCall = cellularAsSecondary(cellPrimary))
                sipCall.ringsQuietly && !cellPrimary.ringsQuietly ->
                    UnifiedCallState(primaryCall = cellPrimary, secondaryCall = sipAsSecondary(sipCall))
                sipCall.phase == CallPhase.INCOMING && cellPrimary.phase != CallPhase.INCOMING ->
                    UnifiedCallState(primaryCall = sipCall, secondaryCall = cellularAsSecondary(cellPrimary))
                // #1050: both legs ringing and the user flipped the front
                // call with Swap — the picked leg is primary so
                // Answer/Decline act on it. Self-healing: honored only
                // while both legs still ring and the id matches a live
                // leg, so stale ids expire on their own.
                ringingFrontCallId != null &&
                    (cellPrimary.phase == CallPhase.INCOMING || cellPrimary.phase == CallPhase.RINGING) &&
                    (sipCall.phase == CallPhase.INCOMING || sipCall.phase == CallPhase.RINGING) &&
                    (ringingFrontCallId == sipCall.callId || ringingFrontCallId == cellPrimary.callId) ->
                    if (ringingFrontCallId == sipCall.callId) {
                        UnifiedCallState(primaryCall = sipCall, secondaryCall = cellularAsSecondary(cellPrimary))
                    } else {
                        UnifiedCallState(primaryCall = cellPrimary, secondaryCall = sipAsSecondary(sipCall))
                    }
                // #827: SIM call waiting beside a live SIP call. The SIP call
                // keeps the screen (and its audio); the ringing SIM call is
                // secondary. A held SIP call does not count as live here: the
                // #449 rule below keeps the ringing SIM call primary then.
                (cellPrimary.phase == CallPhase.INCOMING || cellPrimary.phase == CallPhase.RINGING) &&
                    sipCall.phase == CallPhase.ACTIVE ->
                    UnifiedCallState(primaryCall = sipCall, secondaryCall = cellularAsSecondary(cellPrimary))
                // #449: after a cellular<->SIP swap the held cellular leg stayed
                // primary, so a second Swap re-ran the same plan and left both
                // legs ACTIVE. Prefer the leg that is not held.
                cellPrimary.phase == CallPhase.ON_HOLD && sipCall.phase != CallPhase.ON_HOLD ->
                    UnifiedCallState(primaryCall = sipCall, secondaryCall = cellularAsSecondary(cellPrimary))
                sipCall.phase == CallPhase.ON_HOLD && cellPrimary.phase != CallPhase.ON_HOLD ->
                    UnifiedCallState(primaryCall = cellPrimary, secondaryCall = sipAsSecondary(sipCall))
                else -> UnifiedCallState(primaryCall = cellPrimary, secondaryCall = sipAsSecondary(sipCall))
            }
        }
        cellPrimary != null -> UnifiedCallState(primaryCall = cellPrimary, secondaryCall = cellSecondary)
        sipCall != null -> UnifiedCallState(primaryCall = sipCall, secondaryCall = null)
        else -> UnifiedCallState()
    }

    fun sipAsSecondary(sip: UnifiedCallInfo): SecondaryCallInfo = SecondaryCallInfo(
        callId = sip.callId,
        transportType = CallTransportType.SIP,
        remoteName = sip.remoteName,
        nameSource = sip.nameSource,
        sentName = sip.sentName,
        remoteNumber = sip.remoteNumber,
        phase = sip.phase,
        lineLabel = sip.lineLabel
    )

    fun cellularAsSecondary(cell: UnifiedCallInfo): SecondaryCallInfo = SecondaryCallInfo(
        callId = cell.callId,
        transportType = CallTransportType.CELLULAR,
        remoteName = cell.remoteName,
        nameSource = cell.nameSource,
        remoteNumber = cell.remoteNumber,
        phase = cell.phase,
        lineLabel = cell.lineLabel,
        callerNameAllowsName = cell.callerNameAllowsName,
        sentName = cell.sentName,
        possibleSpam = cell.incomingSpamWarning() != null,
    )

    fun buildAvailableLines(
        sims: List<SimLineDescriptor>,
        accounts: List<SipAccount>,
        statuses: Map<String, AccountStatus>
    ): AvailableLinesSnapshot = AvailableLinesSnapshot(
        sims = sims,
        sips = accounts.map { account ->
            val st = statuses[account.id]
            SipLineDescriptor(
                accountId = account.id,
                displayName = account.displayName,
                username = account.username,
                domain = account.domain,
                enabled = account.enabled,
                registrationState = st?.state ?: RegistrationState.UNREGISTERED,
                registrationDetail = st?.detail.orEmpty(),
                videoEnabled = account.videoEnabled
            )
        }
    )
}

/** After a merge both SIP legs share one screen, so it must know the other leg's protection (#50). */
internal fun UnifiedCallState.withMergedLegProtection(otherSipLeg: UnifiedCallInfo?): UnifiedCallState {
    val primary = primaryCall ?: return this
    if (otherSipLeg == null) {
        // No live other leg: an earlier composition's stamp must not outlive its leg (#50).
        if (primary.mergedLegProtection == null) return this
        return copy(primaryCall = primary.copy(mergedLegProtection = null))
    }
    if (primary.transportType != CallTransportType.SIP || !primary.isConference) return this
    return copy(primaryCall = primary.copy(mergedLegProtection = otherSipLeg.protection))
}
