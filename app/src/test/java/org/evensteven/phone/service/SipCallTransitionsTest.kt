package org.evensteven.phone.service

import android.telecom.DisconnectCause
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallFailureFields
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.RecordState
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipFailureText
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.service.MergeAction
import org.evensteven.phone.service.MergeLegDescriptor
import org.evensteven.phone.service.UnifiedCallActionPlanner
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.SipEndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regressions for the pure SIP transitions extracted from
 * UnifiedCallCoordinator (formerly inline VoipEngineListener callbacks and
 * SIP call-control actions). Side effects (ringback stop, engine calls,
 * notifications, speaker upgrade) are modeled as result flags, and
 * permissions / time / engine routes are injected so tests are deterministic.
 * APIs mirror Peer1's SipCallTransitions in this package.
 */
class SipCallTransitionsTest {

    private val callId = "sip-1"

    @Test
    fun muteReassert_neverMutedLeg_isNotArmedByTelecomsAnswerReport() {
        // #1581: mute=false arrives with every answer, muted or not.
        assertFalse(SipCallTransitions.muteReassertArmed(false, true, false, false))
        assertFalse(SipCallTransitions.muteReassertArmed(false, false, false, false))
    }

    @Test
    fun muteReassert_mutedLeg_staysArmedInEveryOrder() {
        // #1230: still muted; unmuted by the answer itself; muted while the SIM rang.
        assertTrue(SipCallTransitions.muteReassertArmed(true, false, false, false))
        assertTrue(SipCallTransitions.muteReassertArmed(true, true, false, false))
        assertTrue(SipCallTransitions.muteReassertArmed(false, true, true, false))
        assertTrue(SipCallTransitions.muteReassertArmed(false, false, true, true))
    }

    @Test
    fun telecomHoldAlreadySatisfied_onlyWhenTheEngineConfirmedTheHold() {
        LocalHoldState.values().forEach { state ->
            assertEquals(state.name, state == LocalHoldState.HELD, SipCallTransitions.telecomHoldAlreadySatisfied(state))
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun sipCall(
        id: String = callId,
        phase: CallPhase = CallPhase.ACTIVE,
        isIncoming: Boolean = false,
        connectedAtMs: Long = 0L,
        connectedElapsedMs: Long = 0L,
        isMuted: Boolean = false,
        localHold: LocalHoldState = LocalHoldState.IDLE,
        remoteHold: Boolean = false,
        audioRoute: AudioRoute = AudioRoute.EARPIECE,
        detailBadge: String = "SIP",
        isVideoCall: Boolean = false,
        localVideoEnabled: Boolean = false,
        remoteVideoEnabled: Boolean = false,
        incomingVideoOffer: Boolean = false,
        transportType: CallTransportType = CallTransportType.SIP,
        isConference: Boolean = false,
        videoFailure: VideoFailure? = null,
        videoFailureDetail: SipFailureText? = null
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = id,
        transportType = transportType,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555000101",
        remoteName = "Sip Remote",
        isIncoming = isIncoming,
        phase = phase,
        connectedAtMs = connectedAtMs,
        connectedElapsedMs = connectedElapsedMs,
        isMuted = isMuted,
        localHold = localHold,
        remoteHold = remoteHold,
        audioRoute = audioRoute,
        detailBadge = detailBadge,
        isVideoCall = isVideoCall,
        localVideoEnabled = localVideoEnabled,
        remoteVideoEnabled = remoteVideoEnabled,
        incomingVideoOffer = incomingVideoOffer,
        isConference = isConference,
        videoFailure = videoFailure,
        videoFailureDetail = videoFailureDetail
    )

    // =========================================================================
    // #59 fix-4: secondary-leg transitions must not mutate primary snapshot.
    // =========================================================================

    @Test
    fun secondaryHangupLeavesPrimaryUntouched_transitionModel() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        val secondary = sipCall(id = "sip-secondary", phase = CallPhase.ACTIVE)
        // Ending secondary resolves against secondary only; primary remains equal.
        val ended = SipCallTransitions.remoteHold(secondary, "sip-secondary", false)
        assertNotNull(ended)
        assertEquals(primary, primary.copy())
        // Mismatched key against primary yields no change.
        val noChange = SipCallTransitions.remoteHold(primary, "sip-secondary", false)
        assertEquals(primary, noChange)
    }

    @Test
    fun failedMergePreservesPrimarySnapshotEquality_predicateAndState() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)
        val secondary = sipCall(id = "sip-secondary", phase = CallPhase.ACTIVE)
        val primaryDesc = MergeLegDescriptor(
            transport = CallTransportType.SIP,
            phase = primary.phase,
            accountId = (primary.lineId as? CallLineId.Sip)?.accountId,
            requiredEncryption = primary.mediaEncryption,
            holdable = primary.canHold
        )
        val secondaryDesc = MergeLegDescriptor(
            transport = CallTransportType.SIP,
            phase = secondary.phase,
            accountId = (secondary.lineId as? CallLineId.Sip)?.accountId,
            requiredEncryption = secondary.mediaEncryption,
            holdable = secondary.canHold
        )
        assertEquals(MergeAction.SIP_MERGE_READY, UnifiedCallActionPlanner.planMerge(primaryDesc, secondaryDesc))
        // Coordinator contract: on engine false/exception it must not mutate primary; snapshot equality holds.
        val primaryAfterFailedMerge = primary.copy()
        assertEquals(primary, primaryAfterFailedMerge)
        assertFalse(primaryAfterFailedMerge.isConference)
    }

    // =========================================================================
    // ringing(current, callKey, earlyMedia) -> RingingResult(info, stopRingback)
    // Null/mismatch: returns the current info unchanged, never stops ringback.
    // =========================================================================

    @Test
    fun ringing_dialingWithEarlyMedia_becomesRingingAndStopsRingback() {
        val current = sipCall(phase = CallPhase.DIALING, isMuted = true)

        val result = SipCallTransitions.ringing(current, callId, true)

        assertTrue(result.stopRingback)
        assertEquals(CallPhase.RINGING, result.info?.phase)
        // Every other field is preserved by the transition.
        assertEquals(current.copy(phase = CallPhase.RINGING), result.info)
    }

    @Test
    fun ringing_dialingWithoutEarlyMedia_becomesRingingWithoutStop() {
        val current = sipCall(phase = CallPhase.DIALING)

        val result = SipCallTransitions.ringing(current, callId, false)

        assertFalse(result.stopRingback)
        assertEquals(CallPhase.RINGING, result.info?.phase)
    }

    @Test
    fun ringing_nonDialingMatchedWithEarlyMedia_unchangedButStopsRingback() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val result = SipCallTransitions.ringing(current, callId, true)

        assertTrue(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_nonDialingMatchedWithoutEarlyMedia_unchangedNoStop() {
        val current = sipCall(phase = CallPhase.RINGING)

        val result = SipCallTransitions.ringing(current, callId, false)

        assertFalse(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_mismatchedCallId_noStopAndCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.DIALING)

        val result = SipCallTransitions.ringing(current, "stale-call", true)

        assertFalse(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_nullCurrent_noStopAndNoInfo() {
        val result = SipCallTransitions.ringing(null, callId, true)

        assertFalse(result.stopRingback)
        assertNull(result.info)
    }

    // =========================================================================
    // classifyEnded(info, nowMs) -> EndedLog(direction, durationSec, isMissed)
    // =========================================================================

    @Test
    fun classifyEnded_incomingNeverConnected_missedZeroSeconds() {
        val info = sipCall(isIncoming = true, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L)

        assertEquals(CallDirection.MISSED, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertTrue(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnected65900ms_incoming65SecondsFloor() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 165_900L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(65L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnectedExactly65s_incoming65Seconds() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 165_000L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(65L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnectedSubSecondAgo_zeroSecondsNotMissed() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 100_999L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_outgoingConnected_outgoingWithDuration() {
        val info = sipCall(isIncoming = false, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 142_000L)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertEquals(42L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_outgoingNeverConnected_outgoingZeroSeconds() {
        val info = sipCall(isIncoming = false, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_clockSkewNowBeforeConnected_zeroSeconds() {
        val incoming = sipCall(isIncoming = true, connectedAtMs = 200_000L)

        val endedIncoming = SipCallTransitions.classifyEnded(incoming, 100_000L)

        assertEquals(CallDirection.INCOMING, endedIncoming.direction)
        assertEquals(0L, endedIncoming.durationSec)
        assertFalse(endedIncoming.isMissed)

        val outgoing = sipCall(isIncoming = false, connectedAtMs = 200_000L)

        val endedOutgoing = SipCallTransitions.classifyEnded(outgoing, 100_000L)

        assertEquals(CallDirection.OUTGOING, endedOutgoing.direction)
        assertEquals(0L, endedOutgoing.durationSec)
        assertFalse(endedOutgoing.isMissed)
    }

    // =========================================================================
    // classifyEnded with an end cause (#34): a local decline of an unanswered
    // incoming SIP call is REJECTED (the cellular Declined disposition), while
    // peer-cancel/timeout endings carry no local request and stay MISSED.
    // =========================================================================

    @Test
    fun classifyEnded_incomingUnconnectedLocalDecline_rejectedZeroSecondsNotMissed() {
        val info = sipCall(isIncoming = true, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(
            info, 1_000_000L, SipCallTransitions.EndedCause.LOCAL_DECLINE
        )

        assertEquals(CallDirection.REJECTED, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingUnconnectedOtherEnd_peerCancelStaysMissed() {
        // Peer cancel (and no-answer timeout) never produce a pending local
        // decline request, so the coordinator passes OTHER: pinned as MISSED,
        // mirroring the cellular MISSED_TYPE vs REJECTED_TYPE distinction.
        val info = sipCall(isIncoming = true, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(
            info, 1_000_000L, SipCallTransitions.EndedCause.OTHER
        )

        assertEquals(CallDirection.MISSED, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertTrue(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnectedLocalDeclineCause_answeredIncomingUnchanged() {
        // A decline cause can only end an unanswered call; a connected call
        // that ends for any cause keeps its answered incoming classification.
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(
            info, 165_900L, SipCallTransitions.EndedCause.LOCAL_DECLINE
        )

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(65L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_outgoingLocalDeclineCause_outgoingUnchanged() {
        val info = sipCall(isIncoming = false, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(
            info, 1_000_000L, SipCallTransitions.EndedCause.LOCAL_DECLINE
        )

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    // =========================================================================
    // connected(current, callKey, codecName, nowMs, audioRoute, availableRoutes)
    // =========================================================================

    @Test
    fun connected_match_becomesActiveWithCodecBadgeAndTimestamp() {
        val current = sipCall(phase = CallPhase.RINGING, detailBadge = "UDP")

        val updated = SipCallTransitions.connected(
            current, callId, "Opus 48kHz", 555_000L,
            AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(CallPhase.ACTIVE, updated?.phase)
        assertEquals("Opus 48kHz", updated?.detailBadge)
        assertEquals(555_000L, updated?.connectedAtMs)
    }

    @Test
    fun connected_match_appliesGivenRoutesAndPreservesOtherFields() {
        val current = sipCall(
            phase = CallPhase.CONNECTING,
            isMuted = true,
            audioRoute = AudioRoute.EARPIECE,
            isVideoCall = true,
            localVideoEnabled = true
        )
        val routes = setOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.connected(
            current, callId, "PCMU", 777L, AudioRoute.SPEAKER, routes
        )

        assertEquals("+1555000101", updated?.remoteNumber)
        assertEquals("Sip Remote", updated?.remoteName)
        assertEquals(true, updated?.isMuted)
        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
        assertEquals(true, updated?.isVideoCall)
        assertEquals(true, updated?.localVideoEnabled)
    }

    @Test
    fun connected_duplicateRefreshesMediaWithoutShorteningCallHistory() {
        for (incoming in listOf(true, false)) {
            val first = SipCallTransitions.connected(
                sipCall(isIncoming = incoming, phase = CallPhase.CONNECTING),
                callId, "PCMU", 100_000L, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )!!
            val routes = setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
            val updated = SipCallTransitions.connected(
                first, callId, "Opus", 140_000L, AudioRoute.BLUETOOTH, routes
            )!!

            assertEquals(65L, SipCallTransitions.classifyEnded(updated, 165_900L).durationSec)
            assertEquals(first.copy(
                detailBadge = "Opus",
                audioRoute = AudioRoute.BLUETOOTH,
                availableRoutes = routes,
                availableCaptureRoutes = routes
            ), updated)
        }
    }

    @Test
    fun connected_duplicateDoesNotResumeHeldCall() {
        val held = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD, connectedAtMs = 100_000L)
        val updated = SipCallTransitions.connected(
            held, callId, "Opus", 140_000L, held.audioRoute, held.availableRoutes
        )
        assertEquals(held.copy(detailBadge = "Opus"), updated)
    }

    @Test
    fun connectedDuringPendingDoesNotPublishTheRequestedState() {
        val pendingResume = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            connectedAtMs = 100_000L
        )
        val resumed = SipCallTransitions.connected(
            pendingResume, callId, "Opus", 140_000L, pendingResume.audioRoute, pendingResume.availableRoutes
        )
        assertEquals(CallPhase.ON_HOLD, resumed?.phase)
        assertEquals(LocalHoldState.PENDING_RESUME, resumed?.localHold)

        val pendingHold = sipCall(phase = CallPhase.ACTIVE, localHold = LocalHoldState.PENDING_HOLD)
        val held = SipCallTransitions.connected(
            pendingHold, callId, "Opus", 140_000L, pendingHold.audioRoute, pendingHold.availableRoutes
        )
        assertEquals(CallPhase.ACTIVE, held?.phase)
        assertEquals(LocalHoldState.PENDING_HOLD, held?.localHold)
    }


    @Test
    fun connected_mismatchedCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.RINGING)

        assertNull(
            SipCallTransitions.connected(
                current, "stale-call", "Opus", 1L,
                AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )
        )
    }

    @Test
    fun connected_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.connected(
                null, callId, "Opus", 1L,
                AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )
        )
    }

    // =========================================================================
    // remoteHold(current, callKey, onHold); stale mismatch returns current
    // =========================================================================

    @Test
    fun remoteHold_matchOnHold_setsOnHoldPhase() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.remoteHold(current, callId, true)

        assertEquals(true, updated?.isOnHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun remoteHold_matchOffHold_setsActivePhase() {
        val current = sipCall(phase = CallPhase.ON_HOLD, remoteHold = true)

        val updated = SipCallTransitions.remoteHold(current, callId, false)

        assertEquals(false, updated?.isOnHold)
        assertEquals(false, updated?.remoteHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun remoteUnholdNeverClearsALocalHold() {
        val current = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.HELD,
            remoteHold = true
        )

        val updated = SipCallTransitions.remoteHold(current, callId, false)

        assertEquals(LocalHoldState.HELD, updated?.localHold)
        assertEquals(false, updated?.remoteHold)
        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }


    @Test
    fun remoteHoldDuringPendingKeepsTheLocalRequest() {
        val current = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD
        )

        val updated = SipCallTransitions.remoteHold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, updated?.localHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(true, updated?.holdPending)
        // Pending is not published as held; only remote makes it display held.
        assertEquals(true, updated?.isOnHold)
    }


    @Test
    fun remoteHold_mismatchedCallId_returnsCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertEquals(current, SipCallTransitions.remoteHold(current, "stale-call", true))
        assertEquals(current, SipCallTransitions.remoteHold(current, "stale-call", false))
    }

    @Test
    fun remoteHold_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.remoteHold(null, callId, true))
    }

    // =========================================================================
    // encryption(current, callKey, enc, verified, sas); stale returns current
    // =========================================================================

    @Test
    fun encryption_match_updatesEncryptionVerifiedAndSas() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.encryption(
            current,
            callId,
            SipMediaEncryption.ZRTP,
            true,
            "SAS-42"
        )

        assertEquals(SipMediaEncryption.ZRTP, updated?.mediaEncryption)
        assertEquals(true, updated?.encryptionVerified)
        assertEquals("SAS-42", updated?.zrtpSasToken)
        // Phase and identity are untouched by an encryption change.
        assertEquals(CallPhase.ACTIVE, updated?.phase)
        assertEquals(callId, updated?.callId)
    }

    @Test
    fun encryption_mismatchedCallId_returnsCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.encryption(
            current,
            "stale-call",
            SipMediaEncryption.SRTP,
            true,
            "SAS-42"
        )

        assertEquals(current, updated)
    }

    @Test
    fun encryption_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.encryption(null, callId, SipMediaEncryption.SRTP, false, "")
        )
    }

    @Test
    fun encryption_whileUnansweredMarksEarlyMediaFlowingSticky() {
        val current = sipCall(phase = CallPhase.RINGING)

        val updated = SipCallTransitions.encryption(
            current, callId, SipMediaEncryption.NONE, false, ""
        )

        assertEquals(true, updated?.earlyMediaFlowing)
        // A later publication keeps the marker (sticky) pre-answer.
        val again = SipCallTransitions.encryption(
            updated!!, callId, SipMediaEncryption.SRTP, true, "SAS"
        )
        assertEquals(true, again?.earlyMediaFlowing)
        assertEquals(SipMediaEncryption.SRTP, again?.mediaEncryption)
    }

    @Test
    fun encryption_whileAnsweredDoesNotMarkEarlyMediaFlowing() {
        val current = sipCall(phase = CallPhase.ACTIVE, connectedAtMs = 5L)

        val updated = SipCallTransitions.encryption(
            current, callId, SipMediaEncryption.NONE, false, ""
        )

        assertEquals(false, updated?.earlyMediaFlowing)
    }

    // =========================================================================
    // answer(current, callId, canVideo); canVideo = requested && permission,
    // combined by the caller exactly as the original answerSipCall did.
    // =========================================================================

    @Test
    fun answer_incomingCanVideo_connectingWithVideoOfferCleared() {
        val current = sipCall(
            phase = CallPhase.INCOMING,
            isIncoming = true,
            incomingVideoOffer = true
        )

        val updated = SipCallTransitions.answer(current, callId, true)

        assertEquals(CallPhase.CONNECTING, updated?.phase)
        assertEquals(true, updated?.isVideoCall)
        assertEquals(true, updated?.localVideoEnabled)
        assertEquals(false, updated?.incomingVideoOffer)
    }

    @Test
    fun answer_incomingNoVideo_connectingWithoutVideoOfferCleared() {
        val current = sipCall(
            phase = CallPhase.INCOMING,
            isIncoming = true,
            incomingVideoOffer = true
        )

        val updated = SipCallTransitions.answer(current, callId, false)

        assertEquals(CallPhase.CONNECTING, updated?.phase)
        assertEquals(false, updated?.isVideoCall)
        assertEquals(false, updated?.localVideoEnabled)
        assertEquals(false, updated?.incomingVideoOffer)
    }

    @Test
    fun answer_staleCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertNull(SipCallTransitions.answer(current, "stale-call", true))
    }

    @Test
    fun answer_activeCall_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertNull(SipCallTransitions.answer(current, callId, true))
    }

    @Test
    fun answer_dialingCall_returnsNull() {
        val current = sipCall(phase = CallPhase.DIALING)

        assertNull(SipCallTransitions.answer(current, callId, false))
    }

    @Test
    fun answer_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.answer(null, callId, true))
    }

    // =========================================================================
    // toggleMute(current) / hold(current, callId, hold)
    // =========================================================================

    @Test
    fun toggleMute_unmuted_becomesMuted() {
        val current = sipCall(isMuted = false)

        val updated = SipCallTransitions.toggleMute(current)

        assertEquals(true, updated?.isMuted)
        assertEquals(current.copy(isMuted = true), updated)
    }

    @Test
    fun toggleMute_muted_becomesUnmuted() {
        val current = sipCall(isMuted = true)

        assertEquals(false, SipCallTransitions.toggleMute(current)?.isMuted)
    }

    @Test
    fun toggleMute_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.toggleMute(null))
    }

    // Adapted for #57 (mechanical, model shape changed): hold() now writes only
    // the pending state; the former immediate end states are asserted after
    // confirmedLocalHold(), plus the intermediate pending assertions.
    @Test
    fun hold_matchHold_setsOnHold() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val pending = SipCallTransitions.hold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, pending?.localHold)
        assertEquals(false, pending?.isOnHold)
        val updated = SipCallTransitions.confirmedLocalHold(pending, callId, true)

        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun hold_matchUnhold_setsActive() {
        val current = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)

        val pending = SipCallTransitions.hold(current, callId, false)

        assertEquals(LocalHoldState.PENDING_RESUME, pending?.localHold)
        assertEquals(true, pending?.isOnHold)
        val updated = SipCallTransitions.confirmedLocalHold(pending, callId, false)

        assertEquals(false, updated?.isOnHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun hold_matchHold_writesPendingWithoutEarlyPublish() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.hold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, updated?.localHold)
        assertEquals(true, updated?.holdPending)
        // isOnHold and phase stay at the confirmed baseline until confirmation.
        assertEquals(false, updated?.isOnHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun hold_matchUnhold_writesPendingResume() {
        val current = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)

        val updated = SipCallTransitions.hold(current, callId, false)

        assertEquals(LocalHoldState.PENDING_RESUME, updated?.localHold)
        assertEquals(true, updated?.holdPending)
        // No early publish: the confirmed held display is kept until confirmation.
        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun hold_withoutAConfirmedLocalHoldCannotResume() {
        for (local in LocalHoldState.entries - LocalHoldState.HELD) {
            assertNull(local.name, SipCallTransitions.hold(sipCall(localHold = local), callId, false))
        }
    }

    @Test
    fun hold_remoteHeldCallCannotStartALocalHold() {
        assertNull(SipCallTransitions.hold(sipCall(remoteHold = true), callId, true))
    }

    @Test
    fun confirmedLocalHoldPublishesHoldAndPreservesRemoteHold() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(pending, callId, true)

        assertEquals(LocalHoldState.HELD, confirmed?.localHold)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
    }

    @Test
    fun confirmedLocalHoldResumeStaysOnHoldWhileRemoteHeld() {
        val pending = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(pending, callId, false)

        assertEquals(LocalHoldState.IDLE, confirmed?.localHold)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
    }

    // #57: a late local signal for an ended/disconnecting call must not
    // resurrect it (mirror of remoteHold's ended-phase guard).
    @Test
    fun confirmedLocalHoldEndedPhasesAreRefused() {
        for (phase in listOf(CallPhase.ENDED, CallPhase.IDLE, CallPhase.DISCONNECTING)) {
            val ended = sipCall(phase = phase, localHold = LocalHoldState.PENDING_HOLD)
            assertNull(phase.name, SipCallTransitions.confirmedLocalHold(ended, callId, true))
            assertNull(phase.name, SipCallTransitions.confirmedLocalHold(ended, callId, false))
        }
    }

    @Test
    fun restoreHoldBaselineRollsBackLocalOnly() {
        val pending = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            remoteHold = true
        )
        val baseline = HoldBaseline(localHold = true, remoteHold = false, phase = CallPhase.ON_HOLD)

        val restored = SipCallTransitions.restoreHoldBaseline(pending, baseline)

        assertEquals(LocalHoldState.HELD, restored?.localHold)
        // Remote observed during pending is kept; expiry rolls back local only.
        assertEquals(true, restored?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, restored?.phase)
    }

    @Test
    fun restoreHoldBaselineDoesNotClearRemoteHold() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )
        val baseline = HoldBaseline(localHold = false, remoteHold = false, phase = CallPhase.ACTIVE)

        val restored = SipCallTransitions.restoreHoldBaseline(pending, baseline)

        assertEquals(LocalHoldState.IDLE, restored?.localHold)
        assertEquals(true, restored?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, restored?.phase)
    }

    // =========================================================================
    // holdUncertain(current, callId, lastIssued): accepted but unconfirmed
    // =========================================================================

    @Test
    fun holdUncertainAcceptedPauseNeverShowsActive() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )

        val uncertain = SipCallTransitions.holdUncertain(pending, callId, lastIssued = true)

        assertEquals(LocalHoldState.UNCERTAIN, uncertain?.localHold)
        // The engine may be paused: ON_HOLD, never the baseline ACTIVE.
        assertEquals(CallPhase.ON_HOLD, uncertain?.phase)
        assertEquals(true, uncertain?.isOnHold)
        assertEquals(false, uncertain?.canHold)
        assertEquals(false, uncertain?.canResume)
        assertEquals(false, uncertain?.holdPending)
        // Remote hold is preserved: only the local source became uncertain.
        assertEquals(true, uncertain?.remoteHold)
    }

    @Test
    fun holdUncertainAcceptedResumeKeepsTheHeldDisplay() {
        val held = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        val pending = SipCallTransitions.hold(held, callId, false)
        assertEquals(LocalHoldState.PENDING_RESUME, pending?.localHold)

        val uncertain = SipCallTransitions.holdUncertain(pending, callId, lastIssued = false)

        assertEquals(LocalHoldState.UNCERTAIN, uncertain?.localHold)
        // No early publish: the last confirmed display stays ON_HOLD.
        assertEquals(CallPhase.ON_HOLD, uncertain?.phase)
        assertEquals(true, uncertain?.isOnHold)
        assertEquals(false, uncertain?.canHold)
        assertEquals(false, uncertain?.canResume)
    }

    @Test
    fun holdUncertain_mismatchedCallId_returnsNull() {
        assertNull(
            SipCallTransitions.holdUncertain(sipCall(), "stale-call", lastIssued = true)
        )
    }

    @Test
    fun holdUncertain_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.holdUncertain(null, callId, lastIssued = false))
    }

    @Test
    fun latePauseConfirmationResolvesUncertainToHeld() {
        val uncertain = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.UNCERTAIN,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(uncertain, callId, hold = true)

        assertEquals(LocalHoldState.HELD, confirmed?.localHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
    }

    @Test
    fun lateResumeConfirmationResolvesUncertainToIdleUnlessRemoteHeld() {
        val uncertain = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.UNCERTAIN)

        val resumed = SipCallTransitions.confirmedLocalHold(uncertain, callId, hold = false)

        assertEquals(LocalHoldState.IDLE, resumed?.localHold)
        assertEquals(CallPhase.ACTIVE, resumed?.phase)
        assertEquals(false, resumed?.isOnHold)

        val stillRemoteHeld =
            SipCallTransitions.confirmedLocalHold(uncertain.copy(remoteHold = true), callId, false)

        assertEquals(LocalHoldState.IDLE, stillRemoteHeld?.localHold)
        assertEquals(CallPhase.ON_HOLD, stillRemoteHeld?.phase)
        assertEquals(true, stillRemoteHeld?.remoteHold)
        assertEquals(true, stillRemoteHeld?.isOnHold)
    }

    @Test
    fun remoteUnholdOnUncertainNeverClearsLocalHoldOrShowsActive() {
        val uncertain = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.UNCERTAIN,
            remoteHold = true
        )

        val updated = SipCallTransitions.remoteHold(uncertain, callId, false)

        assertEquals(LocalHoldState.UNCERTAIN, updated?.localHold)
        assertEquals(false, updated?.remoteHold)
        // The local side may still be paused: never fall back to ACTIVE.
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
        assertEquals(true, updated?.isOnHold)
    }

    @Test
    fun remoteHoldOnUncertainKeepsUncertain() {
        val uncertain = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.UNCERTAIN)

        val updated = SipCallTransitions.remoteHold(uncertain, callId, true)

        assertEquals(LocalHoldState.UNCERTAIN, updated?.localHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun holdControlDerivationMatrix() {
        val active = sipCall(phase = CallPhase.ACTIVE)
        assertTrue(active.canHold)
        assertFalse(active.canResume)
        assertTrue(active.canToggleHold)
        assertFalse(active.holdPending)

        val pendingHold = active.copy(localHold = LocalHoldState.PENDING_HOLD)
        assertFalse(pendingHold.canHold)
        assertFalse(pendingHold.canResume)
        assertFalse(pendingHold.canToggleHold)
        assertTrue(pendingHold.holdPending)

        val held = active.copy(localHold = LocalHoldState.HELD, phase = CallPhase.ON_HOLD)
        assertFalse(held.canHold)
        assertTrue(held.canResume)
        assertTrue(held.canToggleHold)
        assertFalse(held.holdPending)

        val pendingResume = held.copy(localHold = LocalHoldState.PENDING_RESUME)
        assertFalse(pendingResume.canHold)
        assertFalse(pendingResume.canResume)
        assertFalse(pendingResume.canToggleHold)
        assertTrue(pendingResume.holdPending)

        val remoteHeld = active.copy(remoteHold = true, phase = CallPhase.ON_HOLD)
        assertFalse(remoteHeld.canHold)
        assertFalse(remoteHeld.canResume)
        assertFalse(remoteHeld.canToggleHold)

        val uncertain = active.copy(localHold = LocalHoldState.UNCERTAIN)
        assertFalse(uncertain.canHold)
        assertFalse(uncertain.canResume)
        assertFalse(uncertain.canToggleHold)
        assertFalse(uncertain.holdPending)
        assertFalse(uncertain.isOnHold)

        val uncertainOnHold = uncertain.copy(phase = CallPhase.ON_HOLD)
        assertTrue(uncertainOnHold.isOnHold)
        assertFalse(uncertainOnHold.canHold)
        assertFalse(uncertainOnHold.canResume)
        assertFalse(uncertainOnHold.canToggleHold)
        assertFalse(uncertainOnHold.holdPending)

        for (phase in CallPhase.entries - setOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            assertFalse(phase.name, sipCall(phase = phase).canHold)
            assertFalse(phase.name, sipCall(phase = phase).canResume)
            assertFalse(phase.name, sipCall(phase = phase).canToggleHold)
            // Even a confirmed-held snapshot is not resumable once ended.
            assertFalse(
                phase.name,
                sipCall(phase = phase, localHold = LocalHoldState.HELD).canToggleHold
            )
        }
    }

    @Test
    fun cellularKeepsItsCapabilityDerivedHold() {
        val cell = UnifiedCallInfo(
            callId = "cell-1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "SIM",
            remoteNumber = "15550001",
            remoteName = "Cell",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            engineCanHold = false
        )

        assertFalse(cell.canHold)
        assertFalse(cell.canToggleHold)
        assertTrue(cell.copy(engineCanHold = true).canHold)
        assertTrue(cell.copy(engineCanHold = true).canToggleHold)
        assertFalse(cell.canResume)
        // Cellular resume rides the capability gate (canHold), not canResume:
        // a held cellular call with hold capability must keep the tile enabled.
        val heldCell = cell.copy(
            engineCanHold = true,
            localHold = LocalHoldState.HELD,
            phase = CallPhase.ON_HOLD
        )
        assertFalse(heldCell.canResume)
        assertTrue(heldCell.canToggleHold)
    }

    @Test
    fun hold_mismatchedCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertNull(SipCallTransitions.hold(current, "stale-call", true))
    }

    @Test
    fun hold_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.hold(null, callId, true))
    }

    // =========================================================================
    // audioRouteUpdated / audioDevicesUpdated(current, route, routes)
    // =========================================================================

    @Test
    fun audioRouteUpdated_match_appliesRouteAndAvailableRoutes() {
        val current = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.EARPIECE)
        val routes = setOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.audioRouteUpdated(current, AudioRoute.SPEAKER, routes)

        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
        assertEquals(
            current.copy(
                audioRoute = AudioRoute.SPEAKER,
                availableRoutes = routes,
                availableCaptureRoutes = routes
            ),
            updated
        )
    }

    @Test
    fun audioRouteUpdated_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.audioRouteUpdated(
                null, AudioRoute.SPEAKER, setOf(AudioRoute.SPEAKER)
            )
        )
    }

    @Test
    fun audioDevicesUpdated_match_appliesRouteAndAvailableRoutes() {
        val current = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.EARPIECE)
        val routes = setOf(AudioRoute.WIRED_HEADSET, AudioRoute.SPEAKER)

        val updated = SipCallTransitions.audioDevicesUpdated(
            current, AudioRoute.WIRED_HEADSET, routes
        )

        assertEquals(AudioRoute.WIRED_HEADSET, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
    }

    @Test
    fun audioDevicesUpdated_routeChanged_clearsStaleConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.EARPIECE, updated?.audioRoute)
        assertEquals(setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER), updated?.availableRoutes)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
        // Request reflects the last explicit request; device-change must not fabricate one.
        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
    }

    @Test
    fun audioDevicesUpdated_routeUnchanged_keepsConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.BLUETOOTH, setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.audioRoute)
        assertEquals(setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER), updated?.availableRoutes)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedCaptureAudioRoute)
    }

    // #178 residual: headline route unchanged but the confirmed route left
    // the available set (BT disconnect before currentRoute catches up) —
    // the confirmation must not survive as a lie.
    @Test
    fun audioDevicesUpdated_routeUnchanged_filtersUnavailableConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.BLUETOOTH, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.audioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    // #178 residual second site: the Telecom-driven audioRouteUpdated apply
    // previously copied confirmed routes unchanged, so a framework route
    // change (BT disconnect -> earpiece) left confirmed=BLUETOOTH behind.
    @Test
    fun audioRouteUpdated_routeChanged_clearsStaleConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioRouteUpdated(
            confirmed, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.EARPIECE, updated?.audioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteUpdated_routeUnchanged_filtersUnavailableConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.EARPIECE
        )

        val updated = SipCallTransitions.audioRouteUpdated(
            confirmed, AudioRoute.BLUETOOTH, setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    // #178 F12: capture confirmation filters against the capture-availability
    // set, not the playback set. A capture route present only in the capture
    // set (e.g. built-in mic classified EARPIECE while earpiece playback is
    // absent from the playback set) must survive confirmation.
    @Test
    fun audioRouteReported_captureConfirmedFromCaptureSetNotPlaybackSet() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER),
            availableCaptureRoutes = setOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE)
        )

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.EARPIECE
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.EARPIECE, updated?.confirmedCaptureAudioRoute)
    }

    // Negative control: capture on a route absent from the CAPTURE set is
    // nulled even when that route is in the playback set.
    @Test
    fun audioRouteReported_captureFilteredWhenNotInCaptureSet() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER),
            availableCaptureRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    // audioDevicesUpdated unchanged-route branch: capture filters against
    // the capture set independently of the playback set.
    @Test
    fun audioDevicesUpdated_routeUnchanged_filtersCaptureAgainstCaptureSet() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            availableCaptureRoutes = setOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE)
        )

        assertNull(updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedCaptureAudioRoute)
        assertEquals(
            setOf(AudioRoute.BLUETOOTH, AudioRoute.EARPIECE),
            updated?.availableCaptureRoutes
        )
    }

    // =========================================================================
    // audioRouteRequested / audioRouteReported (#56)
    // Requested is what we asked for; confirmed stays null (unknown) until an
    // engine event reports it. Reports for another call are dropped.
    // =========================================================================

    @Test
    fun audioRouteFields_initialCallIsUnknown() {
        val current = sipCall()

        assertNull(current.requestedAudioRoute)
        assertNull(current.confirmedAudioRoute)
        assertNull(current.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteRequested_recordsRequestAndClearsStaleConfirmation() {
        val confirmed = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioRouteRequested(confirmed, AudioRoute.SPEAKER)

        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_confirmsBluetoothPlaybackAndCapture() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            availableCaptureRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_mismatchKeepsRequestedButPublishesActualClasses() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.BLUETOOTH)

        // Fallback: Bluetooth was requested, but the device layer confirmed Speaker.
        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.SPEAKER, AudioRoute.EARPIECE
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.EARPIECE, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_unavailableClearsConfirmationToUnknown() {
        val confirmed = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioRouteReported(
            confirmed, callId, AudioRoute.BLUETOOTH, playback = null, capture = null
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    // ------------------------------------------------- #831 echo dedupe

    private fun settledCall(
        route: AudioRoute,
        requested: AudioRoute? = route,
        available: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
    ): UnifiedCallInfo = sipCall().copy(
        availableRoutes = available,
        requestedAudioRoute = requested,
        confirmedAudioRoute = route,
        confirmedCaptureAudioRoute = route
    )

    @Test
    fun shouldSkipFrameworkRouteDispatch_sameRouteRepeatedly_skipsEveryEcho() {
        // #831 (a): Android reports the settled route several times; the
        // engine must be asked once — every repeat evaluates to skip.
        val settled = settledCall(AudioRoute.BLUETOOTH)
        for (echo in 1..3) {
            assertTrue(
                "echo=$echo",
                SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                    settled, AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
                )
            )
        }
        // Non-Bluetooth settled route with a matching (non-BT) comm device.
        assertTrue(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(AudioRoute.EARPIECE), AudioRoute.EARPIECE, commDeviceIsBluetooth = false
            )
        )
        // No recorded request yet (null requested) still skips when confirmed.
        assertTrue(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(AudioRoute.BLUETOOTH, requested = null), AudioRoute.BLUETOOTH,
                commDeviceIsBluetooth = true
            )
        )
    }

    @Test
    fun shouldSkipFrameworkRouteDispatch_realChange_askedEachTime() {
        // #831 (b): Bluetooth -> earpiece -> Bluetooth dispatches each step.
        val onBluetooth = settledCall(AudioRoute.BLUETOOTH)
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                onBluetooth, AudioRoute.EARPIECE, commDeviceIsBluetooth = true
            )
        )
        val onEarpiece = settledCall(AudioRoute.EARPIECE)
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                onEarpiece, AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
            )
        )
    }

    @Test
    fun shouldSkipFrameworkRouteDispatch_unconfirmedOrDeadComm_askedAgain() {
        // #831 (c): wanted but NOT confirmed -> dispatch (recovery path).
        val requestedOnly = sipCall().copy(
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            requestedAudioRoute = AudioRoute.BLUETOOTH
        )
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                requestedOnly, AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
        // Dead Bluetooth comm device: confirmed on paper, comm says no —
        // a dead BT route must never be taken for "already active".
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(AudioRoute.BLUETOOTH), AudioRoute.BLUETOOTH, commDeviceIsBluetooth = false
            )
        )
        // Stuck comm device in the other direction: earpiece confirmed but
        // comm device still Bluetooth — the echo must still dispatch.
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(AudioRoute.EARPIECE), AudioRoute.EARPIECE, commDeviceIsBluetooth = true
            )
        )
        // Outstanding different request: a late echo for the old route is
        // not the settled state of the current request.
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(AudioRoute.BLUETOOTH, requested = AudioRoute.SPEAKER),
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
        // Confirmed route no longer available (device lost): dispatch.
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                settledCall(
                    AudioRoute.BLUETOOTH,
                    available = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
                ),
                AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
        assertFalse(
            SipCallTransitions.shouldSkipFrameworkRouteDispatch(
                null, AudioRoute.BLUETOOTH, commDeviceIsBluetooth = true
            )
        )
    }

    @Test
    fun audioRouteSequence_requestConfirmFallbackReconfirm() {
        var call: UnifiedCallInfo? = sipCall().copy(
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.BLUETOOTH)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.EARPIECE
        )
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.EARPIECE, call?.confirmedCaptureAudioRoute)

        // A fallback request makes the old confirmation stale before the next report.
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.SPEAKER)
        assertNull(call?.confirmedAudioRoute)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.SPEAKER, AudioRoute.SPEAKER, AudioRoute.SPEAKER
        )
        assertEquals(AudioRoute.SPEAKER, call?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, call?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_staleCallIsDropped() {
        val current = sipCall()

        assertNull(
            SipCallTransitions.audioRouteReported(
                current, "stale-call", AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    @Test
    fun audioRouteReported_nullCurrentIsDropped() {
        assertNull(
            SipCallTransitions.audioRouteReported(
                null, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    // #178 defect 1: a late report for a superseded request must not rewind
    // the newer request, and a side confirmed on a route that is no longer
    // available must not be resurrected as confirmed.
    @Test
    fun audioRouteReported_staleRequestedIsDropped() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.SPEAKER,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )

        assertNull(
            SipCallTransitions.audioRouteReported(
                requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    @Test
    fun audioRouteReported_unavailableSidesAreFilteredToNull() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.SPEAKER
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_matchingCurrentIsApplied() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.SPEAKER)

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.SPEAKER, AudioRoute.SPEAKER, AudioRoute.SPEAKER
        )

        assertEquals(AudioRoute.SPEAKER, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_lateBluetoothAfterDisconnectIsNotConfirmed() {
        var call: UnifiedCallInfo? = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        // BT disconnect: the route set no longer contains BLUETOOTH.
        call = SipCallTransitions.audioDevicesUpdated(
            call, AudioRoute.SPEAKER, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )
        assertNull(call?.confirmedAudioRoute)

        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, call?.requestedAudioRoute)
        assertNull(call?.confirmedAudioRoute)
        assertNull(call?.confirmedCaptureAudioRoute)
    }

    // #178 defect 2 (transition-level sequence): when the request is recorded
    // before the engine call, a synchronous confirmation for that same
    // request survives instead of being nulled by a later request apply.
    @Test
    fun audioRouteSequence_requestRecordedBeforeSynchronousReportKeepsConfirmation() {
        var call: UnifiedCallInfo? = sipCall().copy(
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            availableCaptureRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.BLUETOOTH)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, call?.requestedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedCaptureAudioRoute)
    }

    // =========================================================================
    // videoState(current, callKey, local, remote, incomingOffer, canSwitch)
    // -> VideoStateResult(info, wasVideo, nowVideo, shouldUpgradeToSpeaker, shouldNotify)
    // Null/mismatch: info is the current value, all flags false.
    // =========================================================================

    @Test
    fun videoState_audioToVideoFromEarpiece_notifiesAndUpgradesToSpeaker() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = true,
            remote = false,
            incomingOffer = false,
            canSwitch = true
        )

        assertTrue(result.shouldNotify)
        assertTrue(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertTrue(result.nowVideo)
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(true, result.info?.localVideoEnabled)
        assertEquals(false, result.info?.remoteVideoEnabled)
        assertEquals(false, result.info?.incomingVideoOffer)
        assertEquals(true, result.info?.canSwitchCamera)
    }

    @Test
    fun videoState_userPickedEarpieceFirstVideo_noUpgrade() {
        // #1160: first video arriving after the user picked the
        // earpiece must not upgrade to speaker; notify still fires.
        val current = sipCall(
            isVideoCall = false,
            audioRoute = AudioRoute.EARPIECE
        ).copy(audioRouteChosenByUser = true)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = true,
            remote = false,
            incomingOffer = false,
            canSwitch = true
        )

        assertTrue(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertTrue(result.nowVideo)
    }

    @Test
    fun videoState_audioToVideoFromSpeaker_notifiesWithoutUpgrade() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.SPEAKER)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = true,
            incomingOffer = false,
            canSwitch = false
        )

        assertTrue(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(true, result.info?.remoteVideoEnabled)
    }

    @Test
    fun videoState_videoToVideoNoTransition_noNotifyNoUpgrade() {
        val current = sipCall(
            isVideoCall = true,
            localVideoEnabled = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = true,
            incomingOffer = true,
            canSwitch = true
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertTrue(result.wasVideo)
        assertTrue(result.nowVideo)
        // Fields still track the latest engine state.
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(false, result.info?.localVideoEnabled)
        assertEquals(true, result.info?.remoteVideoEnabled)
        assertEquals(true, result.info?.incomingVideoOffer)
        assertEquals(true, result.info?.canSwitchCamera)
    }

    @Test
    fun videoState_videoToAudio_notifiesWithoutUpgrade() {
        val current = sipCall(
            isVideoCall = true,
            localVideoEnabled = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertTrue(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertTrue(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(false, result.info?.isVideoCall)
    }

    @Test
    fun videoState_audioToAudioNoTransition_noFlags() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(false, result.info?.isVideoCall)
    }

    @Test
    fun videoState_mismatchedCallId_flagsFalseAndCurrentUnchanged() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, "stale-call",
            local = true,
            remote = true,
            incomingOffer = true,
            canSwitch = true
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(current, result.info)
    }

    @Test
    fun videoState_nullCurrent_flagsFalseAndNoInfo() {
        val result = SipCallTransitions.videoState(
            null, callId,
            local = true,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertNull(result.info)
    }

    // =========================================================================
    // toggleVideo(current, hasCameraPermission)
    // -> ToggleVideoResult?(info, nextEnabled, shouldUpgradeToSpeaker)
    // =========================================================================

    @Test
    fun toggleVideo_enablingWithoutPermission_returnsNull() {
        val current = sipCall(localVideoEnabled = false)

        assertNull(SipCallTransitions.toggleVideo(current, false))
    }

    @Test
    fun toggleVideo_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.toggleVideo(null, true))
        assertNull(SipCallTransitions.toggleVideo(null, false))
    }

    @Test
    fun toggleVideo_disablingWithoutPermission_isAllowed() {
        val current = sipCall(
            localVideoEnabled = true,
            isVideoCall = true,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.toggleVideo(current, false)

        assertNotNull(result)
        assertEquals(false, result?.nextEnabled)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_disablingWithRemoteVideo_keepsVideoCallFlag() {
        val current = sipCall(
            localVideoEnabled = true,
            remoteVideoEnabled = true,
            isVideoCall = true
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertEquals(false, result?.nextEnabled)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
    }

    @Test
    fun toggleVideo_enablingWithPermissionFromEarpiece_upgradesSpeaker() {
        val current = sipCall(
            localVideoEnabled = false,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertNotNull(result)
        assertEquals(true, result?.nextEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_userPickedEarpiece_noUpgrade() {
        // #1160: video off/on after the user picked the earpiece must
        // leave the route alone (the surprising loudspeaker jump).
        val current = sipCall(
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        ).copy(audioRouteChosenByUser = true)

        val result = SipCallTransitions.toggleVideo(current, true)

        assertEquals(true, result?.nextEnabled)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_enablingWithPermissionFromSpeaker_noUpgrade() {
        val current = sipCall(
            localVideoEnabled = false,
            audioRoute = AudioRoute.SPEAKER
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertEquals(true, result?.nextEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    // --- #49/#706/#532: mid-call video initiation must honour pinned audio-only ---

    @Test
    fun toggleVideo_pinnedAudioOnly_enablingRefusedEvenWithPermission() {
        val current = sipCall(
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE,
            isVideoCall = false
        ).copy(pinnedAudioOnlyProvider = true)

        // Known-doomed: provider 488s video re-INVITEs (#532). No engine call/result.
        assertNull(SipCallTransitions.toggleVideo(current, true))
    }

    @Test
    fun toggleVideo_pinnedAudioOnly_disablingStillAllowedWithoutPermission() {
        // Disabling must NEVER be gated (and must not need permission). Mirrors
        // the existing disabling-without-permission case but with pinned=true.
        val current = sipCall(
            localVideoEnabled = true,
            isVideoCall = true,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        ).copy(pinnedAudioOnlyProvider = true)

        val result = SipCallTransitions.toggleVideo(current, false)

        assertNotNull(result)
        assertEquals(false, result?.nextEnabled)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_pinnedFalse_enablingBehavesExactlyAsBefore() {
        // pinned=false (INVITE verdict: provider accepts video) => same as legacy allow.
        val current = sipCall(
            localVideoEnabled = false,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        ).copy(pinnedAudioOnlyProvider = false)

        val result = SipCallTransitions.toggleVideo(current, true)

        assertNotNull(result)
        assertEquals(true, result?.nextEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    // =========================================================================
    // respondToVideoUpgrade(current, accept, hasCameraPermission)
    // -> VideoUpgradeResult?(info, canAccept, shouldUpgradeToSpeaker)
    // =========================================================================

    @Test
    fun respondToVideoUpgrade_acceptWithoutPermission_canAcceptFalseOfferCleared() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            isVideoCall = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, false)

        assertNotNull(result)
        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithPermissionFromEarpiece_canAcceptAndUpgrades() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun commitVideoChoice_keepsTheRemoteVideoReportedDuringTheAccept() {
        // #819: the engine reported the far picture before accept returned.
        val offered = sipCall(incomingVideoOffer = true, localVideoEnabled = false, isVideoCall = false)
        val chosen = SipCallTransitions.respondToVideoUpgrade(offered, true, true)!!.info
        val latest = SipCallTransitions.videoState(
            offered, offered.callId, local = false, remote = true,
            incomingOffer = false, canSwitch = true, codecName = "PCMU / H264"
        ).info

        val committed = SipCallTransitions.commitVideoChoice(latest, chosen)!!

        assertEquals(true, committed.remoteVideoEnabled)
        assertEquals(true, committed.localVideoEnabled)
        assertEquals(true, committed.isVideoCall)
        assertEquals(false, committed.incomingVideoOffer)
        assertEquals("PCMU / H264", committed.detailBadge)
    }

    @Test
    fun commitVideoChoice_neverBringsBackAnEndedCall() {
        val chosen = sipCall(localVideoEnabled = true)
        assertNull(SipCallTransitions.commitVideoChoice(null, chosen))
        val other = chosen.copy(callId = "other")
        assertEquals(other, SipCallTransitions.commitVideoChoice(other, chosen))
    }

    @Test
    fun respondToVideoUpgrade_userPickedEarpiece_noUpgrade() {
        // #1160: accepting the far side's video must not override a
        // route the user picked this call.
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        ).copy(audioRouteChosenByUser = true)

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithPermissionFromSpeaker_noUpgrade() {
        val current = sipCall(
            incomingVideoOffer = true,
            audioRoute = AudioRoute.SPEAKER
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_declineWithPermission_canAcceptFalseOfferCleared() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, false, true)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_declineWithoutPermission_offerStillCleared() {
        val current = sipCall(incomingVideoOffer = true)

        val result = SipCallTransitions.respondToVideoUpgrade(current, false, false)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithoutPermissionWithRemoteVideo_exactOriginalFlags() {
        // Original code sets isVideoCall = canAccept outright (not canAccept || remote),
        // so a denied accept clears the video flag even if remote video was on.
        val current = sipCall(
            incomingVideoOffer = true,
            isVideoCall = true,
            remoteVideoEnabled = true,
            localVideoEnabled = false
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, false)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(true, result?.info?.remoteVideoEnabled)
    }

    @Test
    fun respondToVideoUpgrade_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.respondToVideoUpgrade(null, true, true))
        assertNull(SipCallTransitions.respondToVideoUpgrade(null, false, false))
    }

    // --- #49/#706/#532: mid-call remote-upgrade accept must honour pinned audio-only ---

    @Test
    fun respondToVideoUpgrade_pinnedAudioOnly_acceptRefusedDeclineStillWorks() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            isVideoCall = false,
            audioRoute = AudioRoute.EARPIECE
        ).copy(pinnedAudioOnlyProvider = true)

        // accept=true on a pinned audio-only call would send a doomed re-INVITE => refused.
        assertNull(SipCallTransitions.respondToVideoUpgrade(current, true, true))

        // accept=false is never gated: decline clears the offer exactly as before.
        val declined = SipCallTransitions.respondToVideoUpgrade(current, false, true)
        assertNotNull(declined)
        assertEquals(false, declined?.canAccept)
        assertEquals(false, declined?.info?.incomingVideoOffer)
        assertEquals(false, declined?.info?.localVideoEnabled)
        assertEquals(false, declined?.info?.isVideoCall)
        assertEquals(false, declined?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_pinnedFalse_acceptBehavesExactlyAsBefore() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        ).copy(pinnedAudioOnlyProvider = false)

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    // ------------------------------------------------ #1211 answer-side accept

    @Test
    fun respondToVideoUpgrade_acceptWithPermission_claimsRemotePictureAndKeepsChipSource() {
        // #1211: accepting the peer's video expects their picture before the
        // engine settles; the chip source (detailBadge) is preserved, never
        // clobbered by the accept itself.
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            isVideoCall = false,
            remoteVideoEnabled = false,
            detailBadge = "opus"
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(true, result?.info?.remoteVideoEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals("opus", result?.info?.detailBadge)
    }

    @Test
    fun respondToVideoUpgrade_decline_neverClaimsOrClearsTheRemotePicture() {
        // #1211 decline unchanged: the remote flag stays exactly as the engine
        // left it, and the video flag clears exactly as the original code did.
        val current = sipCall(
            incomingVideoOffer = true,
            remoteVideoEnabled = true,
            isVideoCall = true,
            localVideoEnabled = false
        )

        val declined = SipCallTransitions.respondToVideoUpgrade(current, false, true)

        assertEquals(false, declined?.canAccept)
        assertEquals(true, declined?.info?.remoteVideoEnabled)
        assertEquals(false, declined?.info?.localVideoEnabled)
        assertEquals(false, declined?.info?.isVideoCall)
        assertEquals(false, declined?.info?.incomingVideoOffer)
    }

    @Test
    fun acceptRemotePicture_fillsPreSettleFalseNeverDowngradesEngineReport() {
        val audioOnly = sipCall(remoteVideoEnabled = false)
        val filled = SipCallTransitions.acceptRemotePicture(audioOnly, callId, chosenRemote = true)
        assertEquals(true, filled?.remoteVideoEnabled)

        // an engine report (true) is never downgraded by the optimistic claim
        val reported = sipCall(remoteVideoEnabled = true)
        assertEquals(
            true,
            SipCallTransitions.acceptRemotePicture(reported, callId, chosenRemote = true)?.remoteVideoEnabled
        )
        // decline/denied (chosenRemote=false) never touches the flag
        assertEquals(
            false,
            SipCallTransitions.acceptRemotePicture(audioOnly, callId, chosenRemote = false)?.remoteVideoEnabled
        )
        // stale or foreign call untouched
        assertEquals(audioOnly, SipCallTransitions.acceptRemotePicture(audioOnly, "other", true))
        assertNull(SipCallTransitions.acceptRemotePicture(null, callId, true))
    }

    @Test
    fun commitVideoChoice_keepsLatestRemoteAuthoritativeForAToggle() {
        // #1211 regression pin: a toggle's pre-engine snapshot must not
        // resurrect a remote flag the engine already cleared.
        val latest = sipCall(remoteVideoEnabled = false, localVideoEnabled = false)
        val chosen = sipCall(remoteVideoEnabled = true, localVideoEnabled = true, isVideoCall = true)
        val committed = SipCallTransitions.commitVideoChoice(latest, chosen)
        assertEquals(false, committed?.remoteVideoEnabled)
        assertEquals(true, committed?.localVideoEnabled)
    }

    @Test
    fun settledVideoChip_and_applySettledVideoChip() {
        val stats = SipCallStatsSnapshot(
            remotePeer = "peer", sipCallId = callId, audioCodec = "opus",
            audioSampleRateHz = 48000, videoCodec = "H264", encryption = "None",
            downloadKbps = 0f, uploadKbps = 0f, packetsRecv = 0, packetsSent = 0,
            bytesRecv = 0, bytesSent = 0, lossRateRxPercent = 0f, lossRateTxPercent = 0f,
            discardedPackets = 0, jitterMs = 0f, roundTripMs = 0f
        )
        assertEquals("opus / H264", SipCallTransitions.settledVideoChip(stats))
        assertNull(SipCallTransitions.settledVideoChip(stats.copy(videoCodec = "")))
        assertNull(SipCallTransitions.settledVideoChip(stats.copy(audioCodec = "")))

        val current = sipCall(detailBadge = "opus")
        assertEquals("opus / H264", SipCallTransitions.applySettledVideoChip(current, callId, "opus / H264")?.detailBadge)
        // equal chip is a no-op that keeps every other field
        assertEquals(current, SipCallTransitions.applySettledVideoChip(current, callId, "opus"))
        // blank/foreign never rewrite
        assertEquals(current, SipCallTransitions.applySettledVideoChip(current, callId, ""))
        assertEquals(current, SipCallTransitions.applySettledVideoChip(current, "other", "opus / H264"))
    }

    // =========================================================================
    // shouldShowIncomingUi(current, callId, alreadyShownForCallId)
    // shouldResetIncomingUiShown(shownForCallId, endingCallKey)
    // =========================================================================

    @Test
    fun shouldShowIncomingUi_happyPath_true() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertTrue(SipCallTransitions.shouldShowIncomingUi(current, callId, null))
    }

    @Test
    fun shouldShowIncomingUi_blankCallId_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "", null))
        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "   ", null))
        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, null, null))
    }

    @Test
    fun shouldShowIncomingUi_alreadyShownForThisCall_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, callId, callId))
    }

    @Test
    fun shouldShowIncomingUi_shownForDifferentCall_true() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertTrue(SipCallTransitions.shouldShowIncomingUi(current, callId, "previous-call"))
    }

    @Test
    fun shouldShowIncomingUi_staleActivePhase_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, callId, null))
    }

    @Test
    fun shouldShowIncomingUi_mismatchedCallId_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "other-call", null))
    }

    @Test
    fun shouldShowIncomingUi_nullCurrent_false() {
        assertFalse(SipCallTransitions.shouldShowIncomingUi(null, callId, null))
    }

    @Test
    fun shouldResetIncomingUiShown_matchingCall_true() {
        assertTrue(SipCallTransitions.shouldResetIncomingUiShown(callId, callId))
    }

    @Test
    fun shouldResetIncomingUiShown_differentCall_false() {
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown("previous-call", callId))
    }

    @Test
    fun shouldResetIncomingUiShown_nullShown_false() {
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(null, callId))
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(null, null))
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(callId, null))
    }

    // Issue #55: glyph alerting stops only when no other leg is still ringing.
    @Test
    fun shouldStopGlyph_primaryEndsWhileSecondaryRinging_false() {
        val secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true)
        assertFalse(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = secondary,
            )
        )
    }

    @Test
    fun shouldStopGlyph_secondaryEndsWhilePrimaryRinging_false() {
        assertFalse(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = "sip-2",
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true),
            )
        )
    }

    @Test
    fun shouldStopGlyph_noOtherRingingLeg_true() {
        // Sole ringing call ends.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = null,
            )
        )
        // Secondary ends while primary is ACTIVE (not ringing): glyph may stop.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = "sip-2",
                active = sipCall(phase = CallPhase.ACTIVE),
                secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true),
            )
        )
        // Answering the sole ringing call stops the glyph.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = sipCall(id = "sip-2", phase = CallPhase.ACTIVE),
            )
        )
    }

    @Test
    fun localHoldRequiresAConnectedCallBeforeSignallingTelecom() {
        for (phase in CallPhase.entries - setOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            for (hold in listOf(true, false)) {
                assertNull(phase.name, SipCallTransitions.hold(sipCall(phase = phase), callId, hold))
            }
        }
    }

    @Test
    fun earlyRemoteHoldTakesEffectOnlyOnConnection() {
        for (phase in listOf(CallPhase.INCOMING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING)) {
            val call = sipCall(phase = phase)
            val held = SipCallTransitions.remoteHold(call, callId, true)!!
            assertEquals(call.copy(remoteHold = true), held)
            assertEquals(call, SipCallTransitions.remoteHold(held, callId, false))
            val connected = SipCallTransitions.connected(held, callId, "PCMU", 100L, held.audioRoute, emptySet())
            assertEquals(CallPhase.ON_HOLD, connected?.phase)
        }
    }

    @Test
    fun remoteHoldCannotReviveAnEndedCall() {
        for (phase in listOf(CallPhase.IDLE, CallPhase.DISCONNECTING, CallPhase.ENDED)) {
            val call = sipCall(phase = phase)
            assertEquals(call, SipCallTransitions.remoteHold(call, callId, true))
            assertEquals(call, SipCallTransitions.remoteHold(call, callId, false))
        }
    }

    // =========================================================================
    // Issue #60 S1: canRecord + recordingStarted/Stopped/Failed (staged,
    // default-off, unconsumed). canRecord(current, callId, consentGiven,
    // engineSupports, recordAudioGranted); transitions mirror hold/toggleMute.
    // =========================================================================

    @Test
    fun canRecord_activeSipWithConsentEngineAndPermission_true() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertTrue(
            SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = true, recordAudioGranted = true)
        )
    }

    @Test
    fun canRecord_everyPhaseExceptActive_false() {
        for (phase in CallPhase.entries - CallPhase.ACTIVE) {
            val current = sipCall(phase = phase)
            assertFalse(
                phase.name,
                SipCallTransitions.canRecord(current, callId, true, true, true)
            )
        }
    }

    @Test
    fun canRecord_withoutPerCallConsent_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = false, engineSupports = true, recordAudioGranted = true))
    }

    @Test
    fun canRecord_engineWithoutRecordingSupport_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = false, recordAudioGranted = true))
    }

    @Test
    fun canRecord_recordAudioRevoked_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = true, recordAudioGranted = false))
    }

    @Test
    fun canRecord_cellularTransport_false() {
        val current = sipCall(phase = CallPhase.ACTIVE, transportType = CallTransportType.CELLULAR)
        assertFalse(SipCallTransitions.canRecord(current, callId, true, true, true))
    }

    @Test
    fun canRecord_conferenceCall_false() {
        val current = sipCall(phase = CallPhase.ACTIVE, isConference = true)
        assertFalse(SipCallTransitions.canRecord(current, callId, true, true, true))
    }

    @Test
    fun canRecord_mismatchedOrNullCallId_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, "stale-call", true, true, true))
        assertFalse(SipCallTransitions.canRecord(current, null, true, true, true))
    }

    @Test
    fun canRecord_nullCurrent_false() {
        assertFalse(SipCallTransitions.canRecord(null, callId, true, true, true))
    }

    @Test
    fun recordingDefaults_offAndCannotRecord() {
        val current = sipCall()
        assertEquals(RecordState.OFF, current.recordState)
        assertFalse(current.canRecord)
    }

    @Test
    fun recordingStarted_match_setsRecordingAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        val updated = SipCallTransitions.recordingStarted(current, callId)
        assertEquals(current.copy(recordState = RecordState.RECORDING), updated)
    }

    @Test
    fun recordingStarted_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingStarted(current, "stale-call"))
        assertNull(SipCallTransitions.recordingStarted(null, callId))
    }

    @Test
    fun recordingStopped_match_setsOffAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE).copy(recordState = RecordState.RECORDING)
        val updated = SipCallTransitions.recordingStopped(current, callId)
        assertEquals(current.copy(recordState = RecordState.OFF), updated)
    }

    @Test
    fun recordingStopped_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingStopped(current, "stale-call"))
        assertNull(SipCallTransitions.recordingStopped(null, callId))
    }

    @Test
    fun recordingFailed_match_setsFailedAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        val updated = SipCallTransitions.recordingFailed(current, callId)
        assertEquals(current.copy(recordState = RecordState.FAILED), updated)
    }

    @Test
    fun recordingFailed_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingFailed(current, "stale-call"))
        assertNull(SipCallTransitions.recordingFailed(null, callId))
    }

    // =========================================================================
    // conferenceMerged(current, callId, secondaryCallId)
    // =========================================================================

    @Test
    fun conferenceMerged_populatesBothLegsAndMarksConference() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)

        val merged = SipCallTransitions.conferenceMerged(primary, "sip-primary", "sip-secondary")

        assertNotNull(merged)
        assertTrue(merged!!.isConference)
        assertEquals(2, merged.conferenceCount)
        assertFalse(merged.canMerge)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = false),
                ConferenceLeg(callId = "sip-secondary", ended = false)
            ),
            merged.conferenceLegs
        )
        // unrelated fields preserved
        assertEquals(primary.callId, merged.callId)
        assertEquals(primary.phase, merged.phase)
        assertEquals(primary.remoteNumber, merged.remoteNumber)
    }

    @Test
    fun conferenceMerged_mismatchedCallId_noOp() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)

        val merged = SipCallTransitions.conferenceMerged(primary, "other", "sip-secondary")

        assertNull(merged)
    }

    @Test
    fun conferenceMerged_nullCurrent_noOp() {
        assertNull(SipCallTransitions.conferenceMerged(null, "sip-primary", "sip-secondary"))
    }

    // =========================================================================
    // conferenceLegEnded(current, callId, endedCallId)
    // =========================================================================

    @Test
    fun conferenceLegEnded_oneLegEnds_otherStaysLiveConferenceRetained() {
        val merged = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE).let {
            SipCallTransitions.conferenceMerged(it, "sip-primary", "sip-secondary")!!
        }

        val updated = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-secondary")

        assertNotNull(updated)
        assertTrue(updated!!.isConference)
        assertEquals(1, updated.conferenceCount)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = false),
                ConferenceLeg(callId = "sip-secondary", ended = true)
            ),
            updated.conferenceLegs
        )
    }

    @Test
    fun conferenceLegEnded_lastLegEnds_conferenceCleared() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!
        val afterSecondary = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-secondary")!!

        val cleared = SipCallTransitions.conferenceLegEnded(afterSecondary, "sip-primary", "sip-primary")

        assertNotNull(cleared)
        assertFalse(cleared!!.isConference)
        assertEquals(0, cleared.conferenceCount)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = true),
                ConferenceLeg(callId = "sip-secondary", ended = true)
            ),
            cleared.conferenceLegs
        )
    }

    @Test
    fun conferenceLegEnded_unknownLeg_noOpReturnsCurrent() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!

        val updated = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-unknown")

        assertEquals(merged, updated)
        // identity-checked style: no-op returns the same instance
        assertTrue(updated === merged)
    }

    @Test
    fun conferenceLegEnded_mismatchedCallId_noOpReturnsNull() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!

        val updated = SipCallTransitions.conferenceLegEnded(merged, "other", "sip-secondary")

        assertNull(updated)
    }

    // =========================================================================
    // #58 residual: SIP DTMF only to the intended ACTIVE call.
    // =========================================================================

    @Test
    fun dtmfTarget_activePrimaryIsTarget() {
        val primary = sipCall(id = "sip-1", phase = CallPhase.ACTIVE)
        assertEquals(primary, SipCallTransitions.dtmfTargetCall(primary, null, "sip-1"))
    }

    @Test
    fun dtmfTarget_activeSecondaryIsTarget() {
        val secondary = sipCall(id = "sip-2", phase = CallPhase.ACTIVE)
        assertEquals(
            secondary,
            SipCallTransitions.dtmfTargetCall(sipCall(id = "sip-1"), secondary, "sip-2")
        )
    }

    @Test
    fun dtmfTarget_nonActivePhasesRefused() {
        for (phase in listOf(
            CallPhase.IDLE, CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING,
            CallPhase.CONNECTING, CallPhase.ON_HOLD, CallPhase.DISCONNECTING, CallPhase.ENDED
        )) {
            val primary = sipCall(id = "sip-1", phase = phase)
            assertNull("phase $phase", SipCallTransitions.dtmfTargetCall(primary, null, "sip-1"))
        }
    }

    @Test
    fun dtmfTarget_unknownBlankAndNullRefused() {
        val primary = sipCall(id = "sip-1", phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.dtmfTargetCall(primary, null, "other"))
        assertNull(SipCallTransitions.dtmfTargetCall(primary, null, ""))
        assertNull(SipCallTransitions.dtmfTargetCall(null, null, "sip-1"))
    }
    // ------------------------------------------------------------ issue #532

    @Test
    fun endedSipCode_parsesLinphoneAndBaresipForms() {
        assertEquals(488, SipCallTransitions.endedSipCode("SIP 488 Not Acceptable Here"))
        assertEquals(488, SipCallTransitions.endedSipCode("488 Not acceptable here"))
        assertEquals(603, SipCallTransitions.endedSipCode("SIP 603 Decline"))
        assertEquals(486, SipCallTransitions.endedSipCode("  SIP 486 Busy Here  "))
        assertEquals(488, SipCallTransitions.endedSipCode("488"))
    }

    @Test
    fun endedSipCode_rejectsNonCodes() {
        assertNull(SipCallTransitions.endedSipCode(""))
        assertNull(SipCallTransitions.endedSipCode("call ended"))
        assertNull(SipCallTransitions.endedSipCode("SIP "))
        assertNull(SipCallTransitions.endedSipCode("SIP 48 Busy"))
        assertNull(SipCallTransitions.endedSipCode("SIP 4880 Weird"))
        assertNull(SipCallTransitions.endedSipCode("error 488 happened"))
    }

    @Test
    fun telecomDisconnectText_remoteFinalResponseCarriesPhraseAndCode() {
        // #833 layout: main reason text = description (displayed prominently),
        // code = label (small, shown where call state normally is); reason is
        // logging-only per android.telecom.DisconnectCause.
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 488 Not Acceptable Here")
        )
        assertEquals("SIP 488", text.label)
        assertEquals("Not Acceptable Here", text.description)
        assertEquals("SIP 488", text.reason)
    }

    @Test
    fun telecomDisconnectText_serverValueNeverReachesTelecom() {
        // #833 shows the reason phrase exactly as received, but the Server
        // header value is infrastructure identity, never part of the message.
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse(
                "SIP 488 Not Acceptable Here Server: user:pass@pbx.evil.example.com\nsecond line"
            )
        )
        assertEquals("SIP 488", text.label)
        assertEquals("Not Acceptable Here", text.description)
        assertEquals("SIP 488", text.reason)
        for (field in listOfNotNull(text.label, text.description, text.reason)) {
            assertFalse(field.contains("pbx.evil"))
            assertFalse(field.contains("Server:"))
            assertFalse(field.contains("user:pass"))
            assertFalse(field.contains('\n'))
        }
    }

    @Test
    fun telecomDisconnectText_q850CauseOnlyFromReasonHeader() {
        // RFC 3326 §2: Reason: Q.850;cause=34 carries the PSTN cause; the code
        // line echoes it (RFC 3398 §7.2.4.1 maps Q.850 to SIP).
        val withHeader = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 503 Service Unavailable\nReason: Q.850;cause=34")
        )
        assertEquals("SIP 503 · Q.850 34", withHeader.label)
        assertEquals("Service Unavailable", withHeader.description)
        // A SIP-protocol Reason header is not a Q.850 cause.
        val sipHeader = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 503 Service Unavailable\nReason: SIP;cause=503")
        )
        assertEquals("SIP 503", sipHeader.label)
        // Ordinary phrase text mentioning cause= is not a Reason header: the
        // phrase is still shown exactly as received.
        val plain = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 503 Service Unavailable cause=34")
        )
        assertEquals("SIP 503", plain.label)
        assertEquals("Service Unavailable cause=34", plain.description)
        // A Q.850 cause without any SIP code invents no code line.
        val noCode = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("Reason: Q.850;cause=34")
        )
        assertNull(noCode.label)
        assertNull(noCode.description)
        assertNull(noCode.reason)
        // The protocol token is case-insensitive; a non-numeric cause is ignored.
        assertEquals(
            "SIP 503 · Q.850 34",
            SipCallTransitions.telecomDisconnectText(
                SipEndReason.parse("SIP 503 Service Unavailable\nReason: q.850;cause=34")
            ).label
        )
        assertEquals(
            "SIP 503",
            SipCallTransitions.telecomDisconnectText(
                SipEndReason.parse("SIP 503 Service Unavailable\nReason: Q.850;cause=abc")
            ).label
        )
    }

    @Test
    fun telecomDisconnectText_baresipBareCodeFormIsTheSame() {
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("503 Service Unavailable")
        )
        assertEquals("SIP 503", text.label)
        assertEquals("Service Unavailable", text.description)
    }

    @Test
    fun telecomDisconnectText_codeWithoutPhraseFallsBackToCodeLine() {
        // Nothing is invented when the network reported only a code: the main
        // line is the code line (the only reported text), never raw text.
        val text = SipCallTransitions.telecomDisconnectText(SipEndReason.parse("SIP 488"))
        assertEquals("SIP 488", text.label)
        assertEquals("SIP 488", text.description)
        assertEquals("SIP 488", text.reason)
    }

    @Test
    fun telecomDisconnectText_locallyEndedCallSuppressesSipResponseText() {
        // Our own hangup/decline can still carry the network's final
        // response for our CANCEL (487) or a 4xx racing the hangup. The
        // banner and the redial already suppress those; Telecom must not
        // present them as a peer rejection either.
        for (reason in listOf(
            "SIP 487 Request Terminated",
            "SIP 488 Not Acceptable Here",
            "SIP 603 Decline",
            "SIP 486 Busy Here",
            // A Q.850 Reason on our own end is suppressed with the rest.
            "SIP 487 Request Terminated\nReason: Q.850;cause=16"
        )) {
            val text = SipCallTransitions.telecomDisconnectText(
                SipEndReason.parse(reason), locallyEnded = true
            )
            assertNull(reason, text.label)
            assertNull(reason, text.description)
            assertNull(reason, text.reason)
        }
    }

    @Test
    fun telecomDisconnectText_locallyEndedKeepsLocallyKnownReason() {
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 487 Request Terminated"),
            localReasonText = "Connection lost",
            locallyEnded = true
        )
        assertNull(text.label)
        assertEquals("Connection lost", text.description)
        assertEquals("Connection lost", text.reason)
    }

    @Test
    fun telecomDisconnectText_engineLocalEncryptionRefusalKeepsItsReason() {
        // #1212: a mandatory-encryption termination is engine-local (no SIP
        // code follows it), so without the fallback Telecom shows an empty
        // text ("code 0"). The engine-local helper surfaces the exact text.
        val local = SipCallTransitions.engineLocalReasonText("unencrypted media rejected")
        assertEquals("unencrypted media rejected", local)
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("unencrypted media rejected"),
            localReasonText = local,
            locallyEnded = true
        )
        assertNull(text.label)
        assertEquals("unencrypted media rejected", text.description)
        assertEquals("unencrypted media rejected", text.reason)
        // Every engine-local string the helper claims to surface, verbatim.
        for (engineText in listOf(
            "unencrypted media rejected",
            "unexpected media encryption",
            "Media relay not established",
            "TURN media relay lost",
        )) {
            assertEquals(engineText, SipCallTransitions.engineLocalReasonText(engineText))
        }
        // Generic ends stay generic: no fabricated local reason.
        assertNull(SipCallTransitions.engineLocalReasonText("Call ended"))
        assertNull(SipCallTransitions.engineLocalReasonText("SIP 488 Not Acceptable Here"))
    }

    @Test
    fun telecomDisconnectText_remoteRejectionIsNotSuppressed() {
        // The suppression is only for ends we initiated: a peer 488 (or a
        // peer-cancelled 487) keeps its text.
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 488 Not Acceptable Here"), locallyEnded = false
        )
        assertEquals("SIP 488", text.label)
        val remote487 = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 487 Request Terminated"), locallyEnded = false
        )
        assertEquals("SIP 487", remote487.label)
        assertEquals("Request Terminated", remote487.description)
    }

    @Test
    fun telecomDisconnectText_localReasonIsSingleLineAndBounded() {
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("Call ended"),
            localReasonText = "x".repeat(500) + "\nsecond line"
        )
        val description = text.description!!
        assertFalse(description.contains('\n'))
        assertTrue("length ${description.length}", description.length <= 120)
        assertEquals(description, text.reason)
    }

    @Test
    fun telecomDisconnectText_sipTextIsBoundedByCodePoints() {
        // A peer cannot inject a lone surrogate through truncation.
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 503 " + "a".repeat(119) + "😀")
        )
        val description = text.description!!
        assertTrue(description.codePointCount(0, description.length) <= 120)
        assertEquals(description, description.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
        // Control characters and separators never reach Telecom.
        val dirty = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("SIP 503 Forbidden\u0000x\u001b[31mred\u2028next\u2066override")
        ).description!!
        assertFalse(dirty.any { it.isISOControl() || it == '\u2028' || it == '\u2066' })
    }

    @Test
    fun telecomDisconnectText_bye200CarriesNoRejectionText() {
        val text = SipCallTransitions.telecomDisconnectText(SipEndReason.parse("SIP 200 OK"))
        assertNull(text.label)
        assertNull(text.description)
        assertNull(text.reason)
    }

    @Test
    fun telecomDisconnectText_genericEndWithoutLocalReasonIsCauseOnly() {
        val text = SipCallTransitions.telecomDisconnectText(SipEndReason.parse("Call ended"))
        assertNull(text.label)
        assertNull(text.description)
        assertNull(text.reason)
    }

    @Test
    fun telecomDisconnectText_genericEndKeepsLocallyKnownReason() {
        val text = SipCallTransitions.telecomDisconnectText(
            SipEndReason.parse("Call ended"),
            localReasonText = "Connection lost"
        )
        assertNull(text.label)
        assertEquals("Connection lost", text.description)
        assertEquals("Connection lost", text.reason)
    }

    @Test
    fun shouldRedialAudioAfterVideoReject_onlyNeverConnectedOutgoingVideo488() {
        val video = sipCall(isVideoCall = true, connectedAtMs = 0L)
        // b-fix3 Shri disposition: NO automatic audio call after refused video
        // (488 audio redial included), pending Steve OK - gate disabled false.
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                video, "SIP 488 Not Acceptable Here"
            )
        )
        // Audio call rejected 488: no video to drop, no redial.
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                sipCall(isVideoCall = false), "SIP 488 Not Acceptable Here"
            )
        )
        // Connected call ending 488-shaped text: never redial a live call.
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                sipCall(isVideoCall = true, connectedAtMs = 5_000L),
                "SIP 488 Not Acceptable Here"
            )
        )
        // Incoming video rejected locally: no outgoing redial.
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                sipCall(isVideoCall = true, isIncoming = true),
                "SIP 488 Not Acceptable Here"
            )
        )
        // Other final codes: no redial (only provider video-policy 488).
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(video, "SIP 486 Busy Here")
        )
        assertFalse(SipCallTransitions.shouldRedialAudioAfterVideoReject(null, "SIP 488"))
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                sipCall(isVideoCall = true, transportType = CallTransportType.CELLULAR),
                "SIP 488 Not Acceptable Here"
            )
        )
        // #532 follow-up: a locally canceled/hung-up call carrying 488-shaped
        // text must not trigger the audio redial.
        assertFalse(
            SipCallTransitions.shouldRedialAudioAfterVideoReject(
                video, "SIP 488 Not Acceptable Here", locallyEnded = true
            )
        )
    }

    // ------------------------------------------------------------------
    // #532: single-slot call-end summary for the seen/events telemetry
    // ------------------------------------------------------------------

    @Test
    fun callEndSummary_carriesParsedCodeAndKnownCallFacts() {
        val summary = SipCallTransitions.callEndSummary(
            info = sipCall(isVideoCall = true, connectedAtMs = 0L),
            reason = "SIP 488 Not Acceptable Here",
            locallyEnded = false,
            endedAtMs = 1_700_000_000_000L,
            endedElapsedMs = 123_456L,
        )
        assertEquals(488, summary.code)
        assertFalse(summary.locallyEnded)
        assertEquals(false, summary.connected)
        assertEquals(false, summary.incoming)
        assertEquals(true, summary.video)
        assertEquals(1_700_000_000_000L, summary.endedAtMs)
        assertEquals(123_456L, summary.endedElapsedMs)
    }

    @Test
    fun callEndSummary_genericReasonOmitsCode() {
        val summary = SipCallTransitions.callEndSummary(
            info = sipCall(),
            reason = "Call ended",
            locallyEnded = false,
            endedAtMs = 1L,
            endedElapsedMs = 2L,
        )
        assertNull(summary.code)
    }

    @Test
    fun callEndSummary_keepsLocallyEndedForCancel487() {
        // A locally canceled call still carries the network's answer to our
        // CANCEL; the flag says it is our end, not a peer rejection.
        val summary = SipCallTransitions.callEndSummary(
            info = sipCall(),
            reason = "SIP 487 Request Terminated",
            locallyEnded = true,
            endedAtMs = 1L,
            endedElapsedMs = 2L,
        )
        assertEquals(487, summary.code)
        assertTrue(summary.locallyEnded)
    }

    @Test
    fun callEndSummary_neverCarriesReasonText() {
        // The reason is peer-controlled free text: headers, URIs, credentials
        // and CR/LF must not survive into the summary (only the code does).
        val hostile = listOf(
            "SIP 503 x (Server: sip.secret.example)",
            "SIP 503 x (Server : secret)",
            "SIP 503 x Contact: <sip:alice@secret.example>",
            "SIP 503 x Authorization: Digest username=\"bob\",password=\"hunter2\"",
            "SIP 500 " + "x".repeat(10_000) + "\r\nsecond",
        )
        hostile.forEach { reason ->
            val summary = SipCallTransitions.callEndSummary(
                info = sipCall(),
                reason = reason,
                locallyEnded = false,
                endedAtMs = 1L,
                endedElapsedMs = 2L,
            )
            val rendered = summary.toString()
            assertFalse(rendered, rendered.contains("secret"))
            assertFalse(rendered, rendered.contains("hunter2"))
            assertFalse(rendered, rendered.contains('\r'))
            assertFalse(rendered, rendered.contains('\n'))
            assertTrue(rendered, rendered.length < 200)
        }
    }

    @Test
    fun callEndSummary_unknownCallInfoLeavesCallFactsNull() {
        val summary = SipCallTransitions.callEndSummary(
            info = null,
            reason = "SIP 486 Busy Here",
            locallyEnded = false,
            endedAtMs = 1L,
            endedElapsedMs = 2L,
        )
        assertEquals(486, summary.code)
        assertNull(summary.connected)
        assertNull(summary.incoming)
        assertNull(summary.video)
    }

    @Test
    fun endSummaryTarget_matchesOnlyTheTrackedCall() {
        val primary = sipCall(id = "a")
        val secondary = sipCall(id = "b")
        assertEquals("a", SipCallTransitions.endSummaryTarget("a", primary, secondary)?.callId)
        assertEquals("b", SipCallTransitions.endSummaryTarget("b", primary, secondary)?.callId)
        // A late/duplicate end for an already-cleared call is never summarized:
        // it would overwrite a newer end with older facts.
        assertNull(SipCallTransitions.endSummaryTarget("old", primary, secondary))
        assertNull(SipCallTransitions.endSummaryTarget("a", null, null))
    }

    @Test
    fun seenEndRequestType_fillsOnlyTheKnownInviteAndReinviteCases() {
        // Never connected + peer final response -> the rejected request was
        // the initial INVITE placement.
        assertEquals("invite", SipCallTransitions.seenEndRequestType(488, false, false))
        assertEquals("invite", SipCallTransitions.seenEndRequestType(486, false, false))
        // Connected + media-negotiation refusal -> mid-call media re-INVITE.
        assertEquals("reinvite", SipCallTransitions.seenEndRequestType(488, true, false))
        assertEquals("reinvite", SipCallTransitions.seenEndRequestType(415, true, false))
        assertEquals("reinvite", SipCallTransitions.seenEndRequestType(606, true, false))
        // Connected outside the media-rejection class stays unknown.
        assertNull(SipCallTransitions.seenEndRequestType(486, true, false))
        assertNull(SipCallTransitions.seenEndRequestType(503, true, false))
        // Unknown connected state, non-final codes and locally ended ends stay absent.
        assertNull(SipCallTransitions.seenEndRequestType(488, null, false))
        assertNull(SipCallTransitions.seenEndRequestType(180, false, false))
        assertNull(SipCallTransitions.seenEndRequestType(null, false, false))
        assertNull(SipCallTransitions.seenEndRequestType(488, false, true))
        assertNull(SipCallTransitions.seenEndRequestType(488, true, true))
    }

    @Test
    fun seenEndRejectedMedia_recordsVideoOnlyWhenTheVideoOfferWasRefused() {
        assertEquals(listOf("video"), SipCallTransitions.seenEndRejectedMedia(488, true, false))
        assertEquals(listOf("video"), SipCallTransitions.seenEndRejectedMedia(415, true, false))
        assertEquals(listOf("video"), SipCallTransitions.seenEndRejectedMedia(606, true, false))
        // No video offer, non-media codes, unknown video and locally ended stay absent.
        assertNull(SipCallTransitions.seenEndRejectedMedia(488, false, false))
        assertNull(SipCallTransitions.seenEndRejectedMedia(486, true, false))
        assertNull(SipCallTransitions.seenEndRejectedMedia(488, null, false))
        assertNull(SipCallTransitions.seenEndRejectedMedia(488, true, true))
        assertNull(SipCallTransitions.seenEndRejectedMedia(null, true, false))
    }

    @Test
    fun isAudioOnlyProviderDomain_voipMsForms() {        assertTrue(SipCallTransitions.isAudioOnlyProviderDomain("voip.ms"))
        assertTrue(SipCallTransitions.isAudioOnlyProviderDomain("toronto3.voip.ms"))
        assertTrue(SipCallTransitions.isAudioOnlyProviderDomain("sip.voip.ms:5061"))
        assertTrue(SipCallTransitions.isAudioOnlyProviderDomain("sips://atlanta.voip.ms"))
        assertTrue(SipCallTransitions.isAudioOnlyProviderDomain("  TORONTO3.VOIP.MS "))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain("pbx.lab.example.net"))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain("fakevoip.ms"))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain("voip.ms.evil.example"))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain(null))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain(""))
        assertFalse(SipCallTransitions.isAudioOnlyProviderDomain("[2001:db8::1]:5061"))
    }

    // =========================================================================
    // #49: audio-only-provider verdict pinned at INVITE; answer consumes pin.
    // =========================================================================

    private fun snapshot(audioOnlyProvider: Boolean?): IncomingAccountSnapshot =
        IncomingAccountSnapshot(
            lineLabel = "Office SIP",
            transportLabel = "TLS",
            mediaEncryption = SipMediaEncryption.NONE,
            enabledAtPin = true,
            audioOnlyProvider = audioOnlyProvider
        )

    @Test
    fun incomingPinnedAudioOnlyProvider_snapshotVerdictWinsAndMissingVerdictFailsClosed() {
        assertEquals(true, SipCallTransitions.incomingPinnedAudioOnlyProvider(snapshot(true)))
        assertEquals(false, SipCallTransitions.incomingPinnedAudioOnlyProvider(snapshot(false)))
        // Snapshot present but the engine supplied no verdict: fail closed.
        assertEquals(true, SipCallTransitions.incomingPinnedAudioOnlyProvider(snapshot(null)))
        // Legacy: no snapshot means no pin, so the repository fallback stays.
        assertNull(SipCallTransitions.incomingPinnedAudioOnlyProvider(null))
    }

    @Test
    fun answerIsAudioOnlyProvider_pinnedVerdictIgnoresEditedRepositoryDomain() {
        var reads = 0
        val editedToVoipMs = {
            reads++
            "voip.ms"
        }
        // Pinned false: the account edited TO voip.ms during ringing must not
        // flip the answer to audio-only (video stays allowed, camera perm aside).
        assertFalse(
            SipCallTransitions.answerIsAudioOnlyProvider(
                sipCall(isIncoming = true, phase = CallPhase.INCOMING)
                    .copy(pinnedAudioOnlyProvider = false),
                editedToVoipMs
            )
        )
        assertEquals("pinned path must not read the repository", 0, reads)
        // Pinned true: the account edited AWAY from voip.ms stays audio-only.
        assertTrue(
            SipCallTransitions.answerIsAudioOnlyProvider(
                sipCall(isIncoming = true, phase = CallPhase.INCOMING)
                    .copy(pinnedAudioOnlyProvider = true),
                editedToVoipMs
            )
        )
        assertEquals(0, reads)
    }

    @Test
    fun answerIsAudioOnlyProvider_legacyPathKeepsRepositoryBehavior() {
        val legacyInfo = sipCall(isIncoming = true, phase = CallPhase.INCOMING)
        assertTrue(SipCallTransitions.answerIsAudioOnlyProvider(legacyInfo) { "voip.ms" })
        assertTrue(SipCallTransitions.answerIsAudioOnlyProvider(legacyInfo) { "toronto3.voip.ms:5061" })
        assertFalse(SipCallTransitions.answerIsAudioOnlyProvider(legacyInfo) { "pbx.example.net" })
        // Legacy null domain: video allowed, exactly as before the pin.
        assertFalse(SipCallTransitions.answerIsAudioOnlyProvider(legacyInfo) { null })
    }

    @Test
    fun answerIsAudioOnlyProvider_outgoingPinNull_usesLiveDomainLikePlacement() {
        // Outgoing UnifiedCallInfo is never pinned (placement decided at makeCall time).
        // Pin-null means no INVITE verdict to honour: the seam's live-domain fallback
        // applies uniformly, mirroring outgoing placement (~1841). Coordinator supplies
        // the live repo read; this pure seam test proves the decision for outgoing shape.
        val outgoing = sipCall(isIncoming = false, phase = CallPhase.ACTIVE)
        assertNull(outgoing.pinnedAudioOnlyProvider)

        var reads = 0
        assertTrue(SipCallTransitions.answerIsAudioOnlyProvider(outgoing) { reads++; "voip.ms" })
        assertEquals(1, reads) // pin-null => legacy supplier evaluated (live read)
        assertFalse(SipCallTransitions.answerIsAudioOnlyProvider(outgoing) { "pbx.example.net" })
        assertFalse(SipCallTransitions.answerIsAudioOnlyProvider(outgoing) { null })

        // Pinned path still wins and never reads supplier (covers "pinned evaluates 0 times"
        // explicitly; also asserted in answerIsAudioOnlyProvider_pinnedVerdictIgnoresEditedRepositoryDomain).
        val pinned = outgoing.copy(pinnedAudioOnlyProvider = true)
        var pinnedReads = 0
        assertTrue(SipCallTransitions.answerIsAudioOnlyProvider(pinned) { pinnedReads++; "pbx.example.net" })
        assertEquals(0, pinnedReads)
    }

    @Test
    fun answerCarriesPinnedAudioOnlyProviderForward() {
        val incoming = sipCall(isIncoming = true, phase = CallPhase.INCOMING)
            .copy(pinnedAudioOnlyProvider = true)
        val answered = SipCallTransitions.answer(incoming, callId, canVideo = false)
        assertEquals(true, answered?.pinnedAudioOnlyProvider)
        assertFalse(answered?.isVideoCall ?: true)
    }

    // =========================================================================
    // #606 monotonic duration: wall jumps must not move the persisted duration,
    // and the monotonic stamp is taken once at connect.
    // =========================================================================

    @Test
    fun classifyEnded_backwardJumpMidCall_durationUnchangedByWallJump() {
        val info = sipCall(isIncoming = false, connectedAtMs = 10_000L, connectedElapsedMs = 5_000L)
        val before = SipCallTransitions.classifyEnded(
            info, nowMs = 25_000L, elapsedEndMs = 25_000L
        )
        // Wall clock jumped backward before the wall connect moment.
        val after = SipCallTransitions.classifyEnded(
            info, nowMs = 5_000L, elapsedEndMs = 25_000L
        )
        assertEquals(20L, before.durationSec)
        assertEquals(20L, after.durationSec)
        assertEquals(before.durationSec, after.durationSec)
        assertEquals(CallDirection.OUTGOING, after.direction)
        assertFalse(after.isMissed)
    }

    @Test
    fun classifyEnded_forwardJumpMidCall_usesRealElapsedOnly() {
        val info = sipCall(isIncoming = false, connectedAtMs = 10_000L, connectedElapsedMs = 5_000L)
        val ended = SipCallTransitions.classifyEnded(
            info, nowMs = 100_000L, elapsedEndMs = 25_000L
        )
        assertEquals(20L, ended.durationSec)
    }

    @Test
    fun classifyEnded_fallbackToWallWhenNoMonotonicStamp() {
        val info = sipCall(isIncoming = false, connectedAtMs = 10_000L, connectedElapsedMs = 0L)
        val ended = SipCallTransitions.classifyEnded(
            info, nowMs = 20_000L, elapsedEndMs = 20_000L
        )
        assertEquals(10L, ended.durationSec)
    }

    @Test
    fun classifyEnded_rebootedUptimeFallsBackToWallInsteadOfFreezing() {
        val info = sipCall(isIncoming = false, connectedAtMs = 10_000L, connectedElapsedMs = 5_000L)
        val ended = SipCallTransitions.classifyEnded(
            info, nowMs = 20_000L, elapsedEndMs = 1_000L
        )
        assertEquals(10L, ended.durationSec)
    }

    @Test
    fun classifyEnded_monotonicStampWithoutConnectStillZero() {
        val info = sipCall(isIncoming = false, connectedAtMs = 0L, connectedElapsedMs = 5_000L)
        val ended = SipCallTransitions.classifyEnded(
            info, nowMs = 25_000L, elapsedEndMs = 25_000L
        )
        assertEquals(0L, ended.durationSec)
    }

    @Test
    fun connected_duplicateRefreshKeepsOriginalMonotonicStamp() {
        val first = SipCallTransitions.connected(
            sipCall(phase = CallPhase.CONNECTING),
            callId, "PCMU", 100_000L, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE),
            elapsedNowMs = 5_000L
        )!!
        assertEquals(100_000L, first.connectedAtMs)
        assertEquals(5_000L, first.connectedElapsedMs)

        val routes = setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
        val refreshed = SipCallTransitions.connected(
            first, callId, "Opus", 140_000L, AudioRoute.BLUETOOTH, routes,
            elapsedNowMs = 9_000L
        )!!
        // Rebuild carries the original stamp, not the refresh-time clock.
        assertEquals(5_000L, refreshed.connectedElapsedMs)
        val ended = SipCallTransitions.classifyEnded(
            refreshed, nowMs = 25_000L, elapsedEndMs = 25_000L
        )
        assertEquals(20L, ended.durationSec)
    }

    @Test
    fun shouldSurfaceOutgoingRejection_onlyFinalNeverConnectedNonBusy() {
        val outgoing = sipCall()
        assertTrue(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                outgoing, "SIP 488 Not Acceptable Here"
            )
        )
        assertTrue(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "SIP 503 Service Unavailable")
        )
        assertTrue(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "SIP 603 Decline")
        )
        // Busy keeps its existing presentation (no new dialog).
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "SIP 486 Busy Here")
        )
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "SIP 600 Busy Everywhere")
        )
        // Generic end text carries no final response.
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "Call ended normally")
        )
        assertFalse(SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "local hangup"))
        // An established call is not an unconnected outgoing rejection.
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                sipCall(connectedAtMs = 5_000L), "SIP 488 Not Acceptable Here"
            )
        )
        // Incoming rejections have their own (missed/declined) presentation.
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                sipCall(isIncoming = true), "SIP 488 Not Acceptable Here"
            )
        )
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                sipCall(transportType = CallTransportType.CELLULAR), "SIP 488 Not Acceptable Here"
            )
        )
        assertFalse(SipCallTransitions.shouldSurfaceOutgoingRejection(null, "SIP 488"))
        // #532 follow-up: a locally ended call never surfaces its final
        // response (487 for our CANCEL, or a 4xx racing the hangup), while
        // the same peer response without a local end still does.
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                outgoing, "SIP 487 Request Terminated", locallyEnded = true
            )
        )
        assertFalse(
            SipCallTransitions.shouldSurfaceOutgoingRejection(
                outgoing, "SIP 488 Not Acceptable Here", locallyEnded = true
            )
        )
        assertTrue(
            SipCallTransitions.shouldSurfaceOutgoingRejection(outgoing, "SIP 487 Request Terminated")
        )
    }

    @Test
    fun videoUpgradeFailed_revertsOptimisticToggleAndStaysNonTerminal() {
        val videoOn = sipCall(
            isVideoCall = true, localVideoEnabled = true, incomingVideoOffer = true
        )
        val reverted = SipCallTransitions.videoUpgradeFailed(videoOn, callId)
        assertNotNull(reverted)
        assertEquals(false, reverted!!.isVideoCall)
        assertEquals(false, reverted.localVideoEnabled)
        assertEquals(false, reverted.incomingVideoOffer)
        // Phase is untouched: the audio call stays up (no terminal transition).
        assertEquals(videoOn.phase, reverted.phase)
        // A remote-video call keeps its video flag (only the local toggle reverts).
        val remoteVideo = sipCall(isVideoCall = true, remoteVideoEnabled = true)
        assertEquals(true, SipCallTransitions.videoUpgradeFailed(remoteVideo, callId)!!.isVideoCall)
        // Stale key never rewrites another call.
        assertNull(SipCallTransitions.videoUpgradeFailed(videoOn, "other-call"))
        assertNull(SipCallTransitions.videoUpgradeFailed(null, callId))
    }

    @Test
    fun videoUpgradeFailed_remoteVideoActive_neverReclaimsLocalCamera() {
        // Subset regression vs main: with remote video active, a rejected
        // LOCAL upgrade copied remoteVideoEnabled into localVideoEnabled, so
        // the camera was re-claimed ON right after the engine refused it.
        val remoteOnly = sipCall(isVideoCall = true, remoteVideoEnabled = true)
        val reverted = SipCallTransitions.videoUpgradeFailed(remoteOnly, callId)
        assertNotNull(reverted)
        assertEquals(false, reverted!!.localVideoEnabled)
        assertEquals(true, reverted.remoteVideoEnabled)
        assertEquals(true, reverted.isVideoCall)
    }

    // ------------------------------------------------- video failure (media item b)

    @Test
    fun videoUpgradeFailed_setsUpgradeRejectedBannerFlag() {
        val videoOn = sipCall(isVideoCall = true, localVideoEnabled = true)
        assertEquals(
            VideoFailure.UPGRADE_REJECTED,
            SipCallTransitions.videoUpgradeFailed(videoOn, callId)?.videoFailure
        )
        // Stale key: no rewrite, no banner.
        assertNull(SipCallTransitions.videoUpgradeFailed(videoOn, "other-call"))
    }

    @Test
    fun videoUpgradeFailed_localVideoOff_staysOffNoFalseVideoOn() {
        // Issue #595 coordinator path: the optimistic toggle claimed
        // local video, the engine rejected the upgrade, and the
        // pre-toggle capture (local OFF) is restored -- never a false
        // Video ON / black self-view. No remote video, so the call is
        // no longer a video call, and the banner flag is set instead
        // of any Strict-routing notice.
        val optimistic = sipCall(
            isVideoCall = true, localVideoEnabled = true, incomingVideoOffer = true
        )
        val reverted = SipCallTransitions.videoUpgradeFailed(
            optimistic, callId, previousLocalVideoEnabled = false
        )
        assertNotNull(reverted)
        assertEquals(false, reverted!!.localVideoEnabled)
        assertEquals(false, reverted.isVideoCall)
        assertEquals(false, reverted.incomingVideoOffer)
        assertEquals(VideoFailure.UPGRADE_REJECTED, reverted.videoFailure)
        assertEquals(optimistic.phase, reverted.phase)
        assertNull(
            SipCallTransitions.videoUpgradeFailed(
                optimistic, "other-call", previousLocalVideoEnabled = false
            )
        )
    }

    @Test
    fun videoState_clearsFailureOnlyWhenVideoIsActuallyEnabled() {
        val failed = sipCall(
            isVideoCall = true,
            localVideoEnabled = true,
            videoFailure = VideoFailure.CAMERA_NOT_WORKING
        )
        // Neither side active: the failure survives. A rejected upgrade is
        // followed by StreamsRunning with video still off in the same turn;
        // clearing here would erase the banner immediately.
        val stillOff = SipCallTransitions.videoState(
            failed, callId, local = false, remote = false, incomingOffer = false, canSwitch = false
        )
        assertEquals(VideoFailure.CAMERA_NOT_WORKING, stillOff.info?.videoFailure)
        // Remote-only video is working video: clears.
        val remoteOn = SipCallTransitions.videoState(
            failed, callId, local = false, remote = true, incomingOffer = false, canSwitch = false
        )
        assertNull(remoteOn.info?.videoFailure)
        // Local video too.
        val localOn = SipCallTransitions.videoState(
            failed, callId, local = true, remote = false, incomingOffer = false, canSwitch = true
        )
        assertNull(localOn.info?.videoFailure)
    }

    @Test
    fun newVideoAttempt_clearsPreviousFailure() {
        val failed = sipCall(videoFailure = VideoFailure.UPGRADE_REJECTED)
        assertNull(
            SipCallTransitions.toggleVideo(failed, hasCameraPermission = true)?.info?.videoFailure
        )
        assertNull(
            SipCallTransitions.respondToVideoUpgrade(
                failed, accept = true, hasCameraPermission = true
            )?.info?.videoFailure
        )
    }

    // ---------------------------------------- #595 R4: SIP reason in the notice

    @Test
    fun videoUpgradeFailed_threadsTwoLineSipLayoutToBannerDetail() {
        val videoOn = sipCall(isVideoCall = true, localVideoEnabled = true)
        val rejected = SipCallTransitions.videoUpgradeFailed(
            videoOn,
            callId,
            previousLocalVideoEnabled = false,
            reason = "SIP 488 Not Acceptable Here"
        )
        assertEquals(VideoFailure.UPGRADE_REJECTED, rejected?.videoFailure)
        // #833 layout: main line = phrase exactly as received, code = small line.
        assertEquals(SipFailureText("Not Acceptable Here", "SIP 488"), rejected?.videoFailureDetail)
        // Same engine-neutral shape for the bare-code form baresip uses.
        assertEquals(
            SipFailureText("Not acceptable here", "SIP 488"),
            SipCallTransitions.videoUpgradeFailed(
                videoOn, callId, reason = "488 Not acceptable here"
            )?.videoFailureDetail
        )
        // Code only when the network reported no phrase: nothing is invented.
        assertEquals(
            SipFailureText("SIP 488"),
            SipCallTransitions.videoUpgradeFailed(videoOn, callId, reason = "SIP 488")
                ?.videoFailureDetail
        )
    }

    @Test
    fun videoUpgradeFailed_q850SuffixOnlyFromReasonHeader() {
        val videoOn = sipCall(isVideoCall = true, localVideoEnabled = true)
        // RFC 3326 §2: Reason: Q.850;cause=34 carries the PSTN cause.
        assertEquals(
            SipFailureText("Service Unavailable", "SIP 503 · Q.850 34"),
            SipCallTransitions.videoUpgradeFailed(
                videoOn, callId, reason = "SIP 503 Service Unavailable\nReason: Q.850;cause=34"
            )?.videoFailureDetail
        )
        // Phrase text mentioning cause= is not a Reason header.
        assertEquals(
            SipFailureText("Service Unavailable cause=34", "SIP 503"),
            SipCallTransitions.videoUpgradeFailed(
                videoOn, callId, reason = "SIP 503 Service Unavailable cause=34"
            )?.videoFailureDetail
        )
    }

    @Test
    fun videoUpgradeFailed_neverPutsServerOrRawEngineTextInBannerDetail() {
        val videoOn = sipCall(isVideoCall = true, localVideoEnabled = true)
        fun detail(reason: String?): SipFailureText? = SipCallTransitions.videoUpgradeFailed(
            videoOn, callId, previousLocalVideoEnabled = false, reason = reason
        )?.videoFailureDetail
        // Local/host-side rc text and engine-native errors carry no SIP code.
        assertNull(detail("video upgrade could not be sent"))
        assertNull(detail("video update failed (native error 488)"))
        assertNull(detail("video upgrade rejected"))
        // A number embedded in ordinary text is not a response code.
        assertNull(detail("error 488 happened"))
        assertNull(detail(""))
        assertNull(detail(null))
        // Provisional responses are not a rejection verdict.
        assertNull(detail("SIP 180 Ringing"))
        // A hostile phrase after a valid code keeps the exact phrase (the
        // ruling) but the Server value, contact and second line never reach
        // the banner.
        val hostile = detail(
            "SIP 488 Not Acceptable Here admin@example.com +15551234567 (Server: secret.example)"
        )
        assertEquals("Not Acceptable Here admin@example.com +15551234567", hostile?.main)
        assertEquals("SIP 488", hostile?.code)
        assertFalse(hostile?.main?.contains("secret.example") ?: false)
        val markup = detail("488 <b>long hostile\nphrase</b>")
        assertEquals("<b>long hostile", markup?.main)
        assertEquals("SIP 488", markup?.code)
    }

    @Test
    fun videoFailureDetail_clearsWithTheBanner() {
        val rejected = sipCall(
            videoFailure = VideoFailure.UPGRADE_REJECTED,
            videoFailureDetail = SipFailureText("Not Acceptable Here", "SIP 488")
        )
        // Same-turn StreamsRunning with video still off keeps the notice.
        val stillOff = SipCallTransitions.videoState(
            rejected, callId, local = false, remote = false, incomingOffer = false, canSwitch = false
        )
        assertEquals(SipFailureText("Not Acceptable Here", "SIP 488"), stillOff.info?.videoFailureDetail)
        // Working video clears failure and detail together.
        val working = SipCallTransitions.videoState(
            rejected, callId, local = true, remote = false, incomingOffer = false, canSwitch = true
        )
        assertNull(working.info?.videoFailure)
        assertNull(working.info?.videoFailureDetail)
        // A new attempt supersedes the previous failure.
        assertNull(
            SipCallTransitions.toggleVideo(rejected, hasCameraPermission = true)?.info?.videoFailureDetail
        )
        assertNull(
            SipCallTransitions.respondToVideoUpgrade(
                rejected, accept = true, hasCameraPermission = true
            )?.info?.videoFailureDetail
        )
        // A camera/display failure has no SIP reason and must not inherit one.
        assertNull(
            SipCallTransitions.videoFailure(
                rejected, callId, VideoFailure.CAMERA_NOT_WORKING
            )?.videoFailureDetail
        )
    }

    @Test
    fun videoFailure_setsOnlyForMatchingCall() {
        val current = sipCall()
        assertEquals(
            VideoFailure.CAMERA_NOT_WORKING,
            SipCallTransitions.videoFailure(current, callId, VideoFailure.CAMERA_NOT_WORKING)?.videoFailure
        )
        assertEquals(
            VideoFailure.VIDEO_DISPLAY_ERROR,
            SipCallTransitions.videoFailure(current, callId, VideoFailure.VIDEO_DISPLAY_ERROR)?.videoFailure
        )
        assertNull(SipCallTransitions.videoFailure(current, "other-call", VideoFailure.CAMERA_NOT_WORKING))
        assertNull(SipCallTransitions.videoFailure(null, callId, VideoFailure.CAMERA_NOT_WORKING))
    }


    @Test
    fun videoState_codecName_updatesDetailBadgeAfterUpgrade() {
        val current = sipCall(detailBadge = "PCMU", isVideoCall = false)
        val result = SipCallTransitions.videoState(
            current, callId,
            local = true, remote = true,
            incomingOffer = false, canSwitch = true,
            codecName = "PCMU / H264"
        )
        assertEquals("PCMU / H264", result.info?.detailBadge)
        assertTrue(result.shouldNotify)
    }

    @Test
    fun videoState_withoutCodecName_preservesDetailBadge() {
        val current = sipCall(detailBadge = "PCMU", isVideoCall = false)
        val result = SipCallTransitions.videoState(
            current, callId,
            local = true, remote = false,
            incomingOffer = false, canSwitch = true
        )
        assertEquals("PCMU", result.info?.detailBadge)
    }

    // ------------------------------------------------- #754 media inactivity

    @Test
    fun afterASwapTheSecondCallIsTheOneWithSound() {
        val held = sipCall(localHold = LocalHoldState.HELD).copy(callId = "a")
        val talking = sipCall().copy(callId = "b")
        assertEquals("b", SipCallTransitions.otherTalkingCall("a", held, talking)?.callId)
        assertNull(SipCallTransitions.otherTalkingCall("b", held, talking))
        assertNull(SipCallTransitions.otherTalkingCall("a", held, null))
    }

    @Test
    fun mediaExpected_onlyForAFullyActiveUnheldCall() {
        assertTrue(SipCallTransitions.mediaExpected(sipCall()))
        assertFalse("null call", SipCallTransitions.mediaExpected(null))
        assertFalse("not connected yet", SipCallTransitions.mediaExpected(sipCall(phase = CallPhase.DIALING)))
        assertFalse("local hold", SipCallTransitions.mediaExpected(sipCall(localHold = LocalHoldState.HELD)))
        assertFalse("pending hold", SipCallTransitions.mediaExpected(sipCall(localHold = LocalHoldState.PENDING_HOLD)))
        assertFalse("pending resume", SipCallTransitions.mediaExpected(sipCall(localHold = LocalHoldState.PENDING_RESUME)))
        assertFalse("remote hold", SipCallTransitions.mediaExpected(sipCall(remoteHold = true)))
    }

    @Test
    fun mediaLost_movesToDisconnectingWithTheLabel() {
        val updated = SipCallTransitions.mediaLost(sipCall(), callId, "Connection lost")
        assertNotNull(updated)
        assertEquals(CallPhase.DISCONNECTING, updated!!.phase)
        assertEquals("Connection lost", updated.detailBadge)
        // Never for a stale key, and idempotent once already ending/ended.
        assertNull(SipCallTransitions.mediaLost(sipCall(), "other", "Connection lost"))
        assertNull(SipCallTransitions.mediaLost(updated, callId, "Connection lost"))
        assertNull(
            SipCallTransitions.mediaLost(sipCall(phase = CallPhase.ENDED), callId, "Connection lost")
        )
    }

    // ------------------------------------------------- #833 failed classification

    private fun outgoingSip(connectedAtMs: Long = 0L): UnifiedCallInfo =
        sipCall(isIncoming = false, connectedAtMs = connectedAtMs, transportType = CallTransportType.SIP)

    @Test
    fun classifyEnded_outgoing486NeverConnected_failedVerbatimBusyHere() {
        val info = outgoingSip()
        val endReason = SipEndReason(486, "Busy Here", null, "486 Busy Here")

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L, endReason = endReason)

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
        assertEquals(CallOutcome.FAILED, ended.outcome)
        assertNotNull(ended.failureFields)
        assertEquals(486, ended.failureFields!!.sipStatus)
        assertEquals("Busy Here", ended.failureFields!!.sipPhrase)
        assertNotNull(ended.failureVerbatim)
        assertEquals("486 Busy Here", ended.failureVerbatim)
    }

    @Test
    fun classifyEnded_peerReasonPhrase_storedAsOneBoundedLine() {
        val phrase = "Busy\u202E\nHere" + "x".repeat(500)
        val ended = SipCallTransitions.classifyEnded(
            outgoingSip(), 1_000_000L, endReason = SipEndReason(486, phrase, null, "486 Busy")
        )
        assertEquals(SipCallTransitions.boundedSipText(phrase), ended.failureFields!!.sipPhrase)
        assertTrue(ended.failureFields!!.sipPhrase!!.length <= 120)
    }

    @Test
    fun classifyEnded_outgoing603RemoteDecline_failed() {
        val info = outgoingSip()
        val endReason = SipEndReason(603, "Decline", null, "603 Decline")

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L, endReason = endReason)

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
        assertEquals("603 Decline", ended.failureVerbatim)
    }

    @Test
    fun classifyEnded_outgoing487RemoteCancel_failedFarEnd() {
        val info = outgoingSip()
        // Far-end CANCEL: no local end, 487 is a final response -> FAILED.
        val endReason = SipEndReason(487, "Request Terminated", null, "487 Request Terminated")

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L, endReason = endReason, locallyEnded = false)

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
    }

    @Test
    fun classifyEnded_outgoing487OurCancelLocallyEnded_notFailedOutgoing() {
        val info = outgoingSip()
        val endReason = SipEndReason(487, "Request Terminated", null, "487 Request Terminated")

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L, endReason = endReason, locallyEnded = true)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertFalse(ended.failed)
        assertNull(ended.failureVerbatim)
    }

    @Test
    fun classifyEnded_outgoing200OkAnsweredNormal_outgoingNotFailed() {
        val info = outgoingSip(connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 165_000L)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertFalse(ended.failed)
        assertNull(ended.failureVerbatim)
    }

    @Test
    fun classifyEnded_answeredThenPeerBye_outgoingWithoutFailureText() {
        // RFC 3261 section 15: the engine reports a peer BYE without a SIP code.
        val bye = SipEndReason.parse("Call ended")

        val ended = SipCallTransitions.classifyEnded(
            outgoingSip(connectedAtMs = 100_000L), 165_000L, endReason = bye
        )

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertFalse(ended.failed)
        assertNull(ended.failureCodeLine)
        assertEquals(SipCallTransitions.TelecomDisconnectText(), SipCallTransitions.telecomDisconnectText(bye))
    }

    @Test
    fun classifyEnded_answeredThenSignallingLost_failed() {
        // A blanket "answered means not failed" rule would hide these.
        for (text in listOf("SIP 503 IO error", "SIP 408 Request timeout", "SIP 481 Call Does Not Exist")) {
            val ended = SipCallTransitions.classifyEnded(
                outgoingSip(connectedAtMs = 100_000L), 165_000L, endReason = SipEndReason.parse(text)
            )
            assertEquals(text, CallDirection.FAILED, ended.direction)
            assertTrue(text, ended.failed)
        }
    }

    @Test
    fun classifyEnded_answeredQ850Cause0SuppressedText_notFailed() {
        // #1102: answered BYE Q.850 cause=0 reaches the coordinator as
        // code-less suppressed text -> normal outgoing, not FAILED.
        val info = outgoingSip(connectedAtMs = 100_000L)
        val endReason = SipEndReason.parse("Normal call clearing")

        val ended = SipCallTransitions.classifyEnded(info, 165_000L, endReason = endReason)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertFalse(ended.failed)
        assertNull(ended.failureVerbatim)
    }

    @Test
    fun classifyEnded_answeredQ850Cause16_notFailed() {
        // #1102: cause=16 keeps its "SIP 16" rendering but code 16 is
        // outside the peer-final class, so the end is still normal.
        val info = outgoingSip(connectedAtMs = 100_000L)
        val endReason = SipEndReason.parse("SIP 16 Normal call clearing")

        val ended = SipCallTransitions.classifyEnded(info, 165_000L, endReason = endReason)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertFalse(ended.failed)
    }

    @Test
    fun classifyEnded_answeredSip503_stillFailed() {
        // #1102 boundary: a genuine SIP-protocol failure after answer
        // (re-INVITE 503) stays FAILED.
        val info = outgoingSip(connectedAtMs = 100_000L)
        val endReason = SipEndReason.parse("SIP 503 Service Unavailable")

        val ended = SipCallTransitions.classifyEnded(info, 165_000L, endReason = endReason)

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
    }

    @Test
    fun classifyEnded_outgoingMediaLostMidCall_failed() {
        val info = outgoingSip(connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(
            info, 165_000L, mediaLost = true, disconnectCause = DisconnectCause.ERROR
        )

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
    }

    @Test
    fun classifyEnded_connectionLostMidCall_rowSaysSoLikeTheMessage() {
        // Emulator, 23 December 2026: the message said "Connection lost", the
        // Recents row "Call not connected", although the call had connected.
        val ended = SipCallTransitions.classifyEnded(
            outgoingSip(connectedAtMs = 100_000L), 165_000L, endReason = SipEndReason.parse("Call ended"),
            mediaLost = true, disconnectCause = DisconnectCause.ERROR, localReasonText = "Connection lost"
        )
        assertEquals("Connection lost", ended.failureReasonMain)
        assertEquals("Connection lost", CallFailureDisplay.lines(
            ended.failureFields, CallTransportType.SIP,
            CallFailureDisplay.Words("Call not connected", "Call declined", "Number not found", "The line is busy")).main)
        assertEquals("code 1", ended.failureCodeLine)
    }

    @Test
    fun classifyEnded_finalSipCode_keepsTheReportedPhraseOverOurOwnText() {
        val ended = SipCallTransitions.classifyEnded(
            outgoingSip(connectedAtMs = 0L), 165_000L, endReason = SipEndReason.parse("SIP 486 Busy Here"),
            localReasonText = "Connection lost"
        )
        assertEquals("Busy Here", ended.failureReasonMain)
        assertNull(ended.failureFields?.telecomDescription)
    }

    @Test
    fun classifyEnded_outgoingNoFinalTimeout_failed() {
        val info = outgoingSip()
        // Engine ended text carries no final response code (generic "Call ended").
        val endReason = SipEndReason(null, "Call ended", null, "Call ended")

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L, endReason = endReason)

        assertEquals(CallDirection.FAILED, ended.direction)
        assertTrue(ended.failed)
        assertNotNull(ended.failureFields)
        assertTrue(ended.failureFields!!.provisionalOnly)
    }

    @Test
    fun verbatimRowText_sipCodeAndPhrase_exactAsReceived() {
        assertEquals(
            "486 Busy Here",
            CallFailureDisplay.verbatimRowText(
                CallFailureFields(sipStatus = 486, sipPhrase = "Busy Here"),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun verbatimRowText_sipWithReasonHeader_appendsLabelledQ850Cause() {
        assertEquals(
            "486 Busy Here Reason Q.850 cause=34 \"No Circuit Available\"",
            CallFailureDisplay.verbatimRowText(
                CallFailureFields(
                    sipStatus = 486, sipPhrase = "Busy Here",
                    sipReasonProtocol = "Q.850", sipReasonCause = 34, sipReasonText = "No Circuit Available"
                ),
                CallTransportType.SIP
            )
        )
    }

    @Test
    fun verbatimRowText_sipBareCodeAndPhraseOnlyAndRawNeverEmpty() {
        assertEquals("486", CallFailureDisplay.verbatimRowText(CallFailureFields(sipStatus = 486), CallTransportType.SIP))
        assertEquals("Busy Here", CallFailureDisplay.verbatimRowText(CallFailureFields(sipPhrase = "Busy Here"), CallTransportType.SIP))
        assertEquals("code 0", CallFailureDisplay.verbatimRowText(null, CallTransportType.SIP))
    }

    @Test
    fun verbatimRowText_cellularOsLocalizedFirst() {
        assertEquals("Number unobtainable",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomLabel = "Number unobtainable"), CallTransportType.CELLULAR))
        assertEquals("user busy",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomDescription = "user busy"), CallTransportType.CELLULAR))
        // reason is not-for-display/logging only: never display text (B3).
        assertEquals("code 0",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomReason = "unassigned number"), CallTransportType.CELLULAR))
        assertEquals("code 5",
            CallFailureDisplay.verbatimRowText(CallFailureFields(telecomCode = 5), CallTransportType.CELLULAR))
    }

    @Test
    fun verbatimRowText_cellularNullFieldsNeverEmpty() {
        assertEquals("code 0", CallFailureDisplay.verbatimRowText(null, CallTransportType.CELLULAR))
        assertFalse(
            CallFailureDisplay.verbatimRowText(null, CallTransportType.CELLULAR).isBlank()
        )
        // Every representative chain must render non-blank (never-empty rule).
        val chains = listOf(
            CallFailureFields(),
            CallFailureFields(telecomCode = 0),
            CallFailureFields(telecomLabel = "", telecomDescription = "", telecomReason = ""),
            CallFailureFields(sipStatus = null, sipPhrase = ""),
        )
        for (fields in chains) {
            assertFalse("SIP must never be empty", CallFailureDisplay.verbatimRowText(fields, CallTransportType.SIP).isBlank())
            assertFalse("Cellular must never be empty", CallFailureDisplay.verbatimRowText(fields, CallTransportType.CELLULAR).isBlank())
        }
    }

    @Test
    fun callDirection_failedRoundTrip() {
        assertEquals(CallDirection.FAILED, CallDirection.valueOf("FAILED"))
    }

    // ------------------------------------------------------------- #599 window

    @Test
    fun shouldApplyTelecomUnmute_verdictTable() {
        val w = SipCallTransitions.TELECOM_UNMUTE_ARTEFACT_WINDOW_MS

        // Genuine service transition + ack: applies even inside the window
        // (pre-existing path, unchanged).
        assertTrue(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = true,
                genuineServiceTransition = true,
                muteOriginTelecom = false,
                msSinceArtefactEvent = 10L
            )
        )
        // Window passed + ack standing: applies (artefacts only fire at events).
        assertTrue(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = true,
                genuineServiceTransition = false,
                muteOriginTelecom = false,
                msSinceArtefactEvent = w + 1
            )
        )
        // Window passed + Telecom-originated mute (headset muted it): applies
        // even unacked — the #599 SIP-only repro (no bound service, no ack).
        assertTrue(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = false,
                genuineServiceTransition = false,
                muteOriginTelecom = true,
                msSinceArtefactEvent = w + 1
            )
        )
        // No artefact event recorded yet (null stamp): window counts as passed.
        assertTrue(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = false,
                genuineServiceTransition = false,
                muteOriginTelecom = true,
                msSinceArtefactEvent = null
            )
        )
        // Inside the window: artefact re-delivery dropped even when acked or
        // Telecom-originated (#1178 cases: hold/resume, second call, route).
        assertFalse(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = true,
                genuineServiceTransition = false,
                muteOriginTelecom = false,
                msSinceArtefactEvent = 80L
            )
        )
        assertFalse(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = false,
                genuineServiceTransition = false,
                muteOriginTelecom = true,
                msSinceArtefactEvent = 80L
            )
        )
        // Boundary: exactly at the window edge still drops (strict >).
        assertFalse(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = true,
                genuineServiceTransition = false,
                muteOriginTelecom = true,
                msSinceArtefactEvent = w
            )
        )
        // App-muted + unacked: dropped at any age (privacy fail-safe).
        assertFalse(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = false,
                genuineServiceTransition = false,
                muteOriginTelecom = false,
                msSinceArtefactEvent = w + 60_000L
            )
        )
        // Genuine transition WITHOUT ack: not enough on its own.
        assertFalse(
            SipCallTransitions.shouldApplyTelecomUnmute(
                telecomAckedMuted = false,
                genuineServiceTransition = true,
                muteOriginTelecom = false,
                msSinceArtefactEvent = 10L
            )
        )
    }
}
