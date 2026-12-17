package org.evensteven.phone.service

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RecordState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo

/** Pure SIP call-state transitions extracted from the coordinator's VoIP listener. */
object SipCallTransitions {

    data class RingingResult(val info: UnifiedCallInfo?, val stopRingback: Boolean)

    /**
     * Null/mismatched call returns the current info without stopping ringback
     * (the original returns early before stopping it); a match may move DIALING to RINGING.
     */
    fun ringing(current: UnifiedCallInfo?, callKey: String?, earlyMedia: Boolean): RingingResult {
        if (current == null || current.callId != callKey) return RingingResult(current, false)
        val info = if (current.phase == CallPhase.DIALING) current.copy(phase = CallPhase.RINGING) else current
        return RingingResult(info, earlyMedia)
    }

    data class EndedLog(val direction: CallDirection, val durationSec: Long, val isMissed: Boolean)

    fun classifyEnded(info: UnifiedCallInfo, nowMs: Long): EndedLog {
        val durationSec = if (info.connectedAtMs > 0L) {
            ((nowMs - info.connectedAtMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val direction = when {
            info.isIncoming && info.connectedAtMs == 0L -> CallDirection.MISSED
            info.isIncoming -> CallDirection.INCOMING
            else -> CallDirection.OUTGOING
        }
        return EndedLog(direction, durationSec, direction == CallDirection.MISSED)
    }

    fun connected(
        current: UnifiedCallInfo?,
        callKey: String?,
        codecName: String,
        nowMs: Long,
        audioRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return null
        return current.copy(
            phase = if (current.isOnHold) CallPhase.ON_HOLD else CallPhase.ACTIVE,
            connectedAtMs = current.connectedAtMs.takeIf { it > 0L } ?: nowMs,
            detailBadge = codecName,
            audioRoute = audioRoute,
            availableRoutes = availableRoutes
        )
    }

    fun remoteHold(current: UnifiedCallInfo?, callKey: String?, onHold: Boolean): UnifiedCallInfo? {
        if (current == null) return null
        if (current.callId != callKey) return current
        return when (current.phase) {
            CallPhase.ACTIVE, CallPhase.ON_HOLD -> hold(current, callKey, onHold)
            // Remember early remote state until connected() confirms the call.
            CallPhase.INCOMING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING ->
                current.copy(isOnHold = onHold)
            CallPhase.IDLE, CallPhase.DISCONNECTING, CallPhase.ENDED -> current
        }
    }

    fun encryption(
        current: UnifiedCallInfo?,
        callKey: String?,
        enc: SipMediaEncryption,
        verified: Boolean,
        sas: String
    ): UnifiedCallInfo? {
        if (current == null) return null
        if (current.callId != callKey) return current
        return current.copy(
            mediaEncryption = enc,
            encryptionVerified = verified,
            zrtpSasToken = sas
        )
    }

    fun answer(current: UnifiedCallInfo?, callId: String?, canVideo: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callId || current.phase != CallPhase.INCOMING) return null
        return current.copy(
            phase = CallPhase.CONNECTING,
            isVideoCall = canVideo,
            localVideoEnabled = canVideo,
            incomingVideoOffer = false
        )
    }

    fun toggleMute(current: UnifiedCallInfo?): UnifiedCallInfo? {
        val info = current ?: return null
        return info.copy(isMuted = !info.isMuted)
    }

    fun hold(current: UnifiedCallInfo?, callId: String?, hold: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        // A non-null result authorizes both engine and Telecom actions.
        if (current.phase != CallPhase.ACTIVE && current.phase != CallPhase.ON_HOLD) return null
        return current.copy(
            isOnHold = hold,
            phase = if (hold) CallPhase.ON_HOLD else CallPhase.ACTIVE
        )
    }

    fun conferenceMerged(
        current: UnifiedCallInfo?,
        callId: String?,
        secondaryCallId: String
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        val legs = listOf(
            org.evensteven.phone.model.ConferenceLeg(callId = callId, ended = false),
            org.evensteven.phone.model.ConferenceLeg(callId = secondaryCallId, ended = false)
        )
        return current.copy(
            isConference = true,
            conferenceCount = legs.count { !it.ended },
            conferenceLegs = legs,
            canMerge = false
        )
    }

    fun conferenceLegEnded(
        current: UnifiedCallInfo?,
        callId: String?,
        endedCallId: String
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        val legIndex = current.conferenceLegs.indexOfFirst { it.callId == endedCallId }
        if (legIndex < 0) return current
        val updatedLegs = current.conferenceLegs.toMutableList()
        val leg = updatedLegs[legIndex]
        if (leg.ended) return current
        updatedLegs[legIndex] = leg.copy(ended = true)
        val liveCount = updatedLegs.count { !it.ended }
        return if (liveCount == 0) {
            current.copy(
                isConference = false,
                conferenceCount = 0,
                conferenceLegs = updatedLegs,
                canMerge = false
            )
        } else {
            current.copy(
                isConference = true,
                conferenceCount = liveCount,
                conferenceLegs = updatedLegs,
                canMerge = false
            )
        }
    }

    /**
     * Issue #60 S1 eligibility gate, staged default-off: true only for the
     * identified ACTIVE, non-conference SIP call when per-call consent was
     * given, the engine reports recording support, and RECORD_AUDIO is
     * granted. No caller consumes this yet; it captures nothing. Stopping an
     * active recording on hold/end is the future caller's job.
     */
    fun canRecord(
        current: UnifiedCallInfo?,
        callId: String?,
        consentGiven: Boolean,
        engineSupports: Boolean,
        recordAudioGranted: Boolean
    ): Boolean {
        if (current == null || current.callId != callId) return false
        if (current.transportType != CallTransportType.SIP) return false
        if (current.phase != CallPhase.ACTIVE) return false
        if (current.isConference) return false
        return consentGiven && engineSupports && recordAudioGranted
    }

    fun recordingStarted(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.RECORDING)
    }

    fun recordingStopped(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.OFF)
    }

    fun recordingFailed(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.FAILED)
    }

    fun audioDevicesUpdated(
        current: UnifiedCallInfo?,
        audioRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? = current?.copy(audioRoute = audioRoute, availableRoutes = availableRoutes)

    fun audioRouteUpdated(
        current: UnifiedCallInfo?,
        currentRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? = current?.copy(audioRoute = currentRoute, availableRoutes = availableRoutes)

    /**
     * Records a route request: the same optimistic [UnifiedCallInfo.audioRoute]
     * assignment as before, plus the requested/confirmed split. A new request
     * makes the old confirmation stale, so both confirmed sides return to
     * unknown until an engine event reports the new route.
     */
    fun audioRouteRequested(current: UnifiedCallInfo?, route: AudioRoute): UnifiedCallInfo? =
        current?.copy(
            audioRoute = route,
            requestedAudioRoute = route,
            confirmedAudioRoute = null,
            confirmedCaptureAudioRoute = null
        )

    /**
     * Applies an engine route report only to the call it identifies. Any other
     * key returns null so the coordinator drops the stale event, mirroring
     * [connected]/[hold]. Null playback/capture mean the engine could not
     * confirm that side; they never inherit an older value.
     */
    fun audioRouteReported(
        current: UnifiedCallInfo?,
        callKey: String?,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ): UnifiedCallInfo? {
        if (current == null || callKey == null || current.callId != callKey) return null
        return current.copy(
            requestedAudioRoute = requested,
            confirmedAudioRoute = playback,
            confirmedCaptureAudioRoute = capture
        )
    }

    data class VideoStateResult(
        val info: UnifiedCallInfo?,
        val wasVideo: Boolean,
        val nowVideo: Boolean,
        val shouldUpgradeToSpeaker: Boolean,
        val shouldNotify: Boolean
    )

    fun videoState(
        current: UnifiedCallInfo?,
        callKey: String?,
        local: Boolean,
        remote: Boolean,
        incomingOffer: Boolean,
        canSwitch: Boolean
    ): VideoStateResult {
        if (current == null || current.callId != callKey) {
            return VideoStateResult(current, false, false, false, false)
        }
        val wasVideo = current.isVideoCall
        val nowVideo = local || remote
        val updated = current.copy(
            isVideoCall = nowVideo,
            localVideoEnabled = local,
            remoteVideoEnabled = remote,
            incomingVideoOffer = incomingOffer,
            canSwitchCamera = canSwitch
        )
        return VideoStateResult(
            info = updated,
            wasVideo = wasVideo,
            nowVideo = nowVideo,
            shouldUpgradeToSpeaker = nowVideo && !wasVideo && current.audioRoute == AudioRoute.EARPIECE,
            shouldNotify = nowVideo != wasVideo
        )
    }

    data class ToggleVideoResult(
        val info: UnifiedCallInfo,
        val nextEnabled: Boolean,
        val shouldUpgradeToSpeaker: Boolean
    )

    fun toggleVideo(current: UnifiedCallInfo?, hasCameraPermission: Boolean): ToggleVideoResult? {
        val info = current ?: return null
        val nextEnabled = !info.localVideoEnabled
        if (nextEnabled && !hasCameraPermission) return null
        val updated = info.copy(
            localVideoEnabled = nextEnabled,
            isVideoCall = nextEnabled || info.remoteVideoEnabled,
            incomingVideoOffer = false
        )
        return ToggleVideoResult(
            info = updated,
            nextEnabled = nextEnabled,
            shouldUpgradeToSpeaker = nextEnabled && info.audioRoute == AudioRoute.EARPIECE
        )
    }

    data class VideoUpgradeResult(
        val info: UnifiedCallInfo,
        val canAccept: Boolean,
        val shouldUpgradeToSpeaker: Boolean
    )

    fun respondToVideoUpgrade(
        current: UnifiedCallInfo?,
        accept: Boolean,
        hasCameraPermission: Boolean
    ): VideoUpgradeResult? {
        val info = current ?: return null
        val canAccept = accept && hasCameraPermission
        val updated = info.copy(
            incomingVideoOffer = false,
            localVideoEnabled = canAccept,
            isVideoCall = canAccept
        )
        return VideoUpgradeResult(
            info = updated,
            canAccept = canAccept,
            shouldUpgradeToSpeaker = canAccept && info.audioRoute == AudioRoute.EARPIECE
        )
    }

    fun shouldShowIncomingUi(
        current: UnifiedCallInfo?,
        callId: String?,
        alreadyShownForCallId: String?
    ): Boolean {
        if (callId.isNullOrBlank()) return false
        if (alreadyShownForCallId == callId) return false
        if (current == null) return false
        if (current.callId != callId) return false
        return current.phase == CallPhase.INCOMING
    }

    /** Mirrors the coordinator's incoming-attach validation; [alreadyBound] is a live binding to another connection. */
    fun canAttachIncoming(
        current: UnifiedCallInfo?,
        callId: String,
        connectionCallId: String?,
        connectionAccountId: String,
        connectionIsIncoming: Boolean,
        alreadyBound: Boolean
    ): Boolean {
        if (callId.isBlank() || alreadyBound || current == null) return false
        if (current.callId != callId || current.phase != CallPhase.INCOMING) return false
        if (connectionCallId != callId || !connectionIsIncoming) return false
        return current.lineId == CallLineId.Sip(connectionAccountId)
    }

    fun shouldResetIncomingUiShown(shownForCallId: String?, endingCallKey: String?): Boolean =
        shownForCallId != null && shownForCallId == endingCallKey
}

// Top-level aliases for the nested result types (same underlying types).
typealias RingingResult = SipCallTransitions.RingingResult
typealias EndedLog = SipCallTransitions.EndedLog
typealias VideoStateResult = SipCallTransitions.VideoStateResult
typealias ToggleVideoResult = SipCallTransitions.ToggleVideoResult
typealias VideoUpgradeResult = SipCallTransitions.VideoUpgradeResult
