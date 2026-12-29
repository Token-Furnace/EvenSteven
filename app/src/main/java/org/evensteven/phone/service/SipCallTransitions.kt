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
import org.evensteven.phone.sip.AudioOnlyProviderPolicy
import org.evensteven.phone.sip.BluetoothAudioRoutePolicy
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.SipEndReason
import org.evensteven.phone.sip.parseReasonHeader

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

    /**
     * The result of classifying a call end: direction, duration, missed flag,
     * plus the additive #833 failure-carry fields.
     *
     * [failureFields]/[failureVerbatim]/[failed]/[outcome] are defaulted so all
     * existing callers keep compiling unchanged. When [failed] is true the
     * direction is [CallDirection.FAILED] and [outcome] is
     * [CallOutcome.FAILED]; otherwise the pre-#833 direction/outcome is
     * preserved.
     */
    data class EndedLog(
        val direction: CallDirection,
        val durationSec: Long,
        val isMissed: Boolean,
        val failureFields: CallFailureFields? = null,
        val failureVerbatim: String? = null,
        val failureReasonMain: String? = null,
        val failureCodeLine: String? = null,
        val failed: Boolean = false,
        val outcome: CallOutcome? = null,
    )

    /**
     * Why a SIP call ended, as far as history classification cares. Mirrors the
     * cellular CallLog distinction between a user-rejected call (REJECTED_TYPE)
     * and an unanswered one (MISSED_TYPE): [LOCAL_DECLINE] is set only when a
     * pending local decline request (DisconnectCause.REJECTED) produced the
     * end. Peer cancel and no-answer timeout never carry a local request, so
     * they stay [OTHER] and classify as missed, as before.
     */
    enum class EndedCause { LOCAL_DECLINE, OTHER }

    /**
     * Classify how a SIP call ended, with #833 honest failure reporting.
     *
     * Steve ruling #833 (20:03:48Z): a failed / ended-early outgoing call is
     * logged [CallDirection.FAILED], never a normal [CallDirection.OUTGOING];
     * the row/list shows verbatim-first exactly what the OS/network reported,
     * never empty.
     *
     * Classification (outgoing, [info.isIncoming] == false):
     *   - a peer final SIP response (endReason.isFinalResponse, 3xx-6xx) that
     *     is NOT our own locally-initiated end (#532 suppression: our CANCEL
     *     can still carry the network's 487) -> FAILED;
     *   - ERROR media-loss ([mediaLost]) -> FAILED, including answered-then
     *     dropped-early ([connectedAtMs] > 0);
     *   - no-final-response timeout (an end reason with no final code, never
     *     connected, not locally ended, not media-lost) -> FAILED;
     *   - Telecom ERROR/BUSY disconnect cause -> FAILED;
     *   - otherwise (200 OK answered, normal LOCAL/REMOTE hangup after answer,
     *     our locally-ended 487 CANCEL) -> OUTGOING, failed=false.
     *
     * Incoming calls are unchanged (MISSED / REJECTED / INCOMING as before);
     * [locallyEnded] with a 487-from-our-CANCEL keeps OUTGOING and
     * [failureVerbatim] stays null.
     *
     * @param endReason the parsed engine ended-reason (SIP code/phrase), or null.
     * @param locallyEnded true when the end was our own hangup/decline
     *     (DisconnectCause.LOCAL / REJECTED).
     * @param disconnectCause the Telecom DisconnectCause code
     *     (default DisconnectCause.REMOTE).
     * @param mediaLost true when the end was caused by media loss
     *     (DisconnectCause.ERROR).
     * @param provisionalCodes the provisional response codes (180/183)
     *     observed app-side, if any.
     * @param waitMs INVITE-start to end wait duration in ms, if tracked.
     * @param localReasonText this app's own reason, such as "Connection lost".
     *     Kept only without a final SIP code, as in [telecomDisconnectText], so
     *     the row says the same as the message.
     */
    fun classifyEnded(
        info: UnifiedCallInfo,
        nowMs: Long,
        cause: EndedCause = EndedCause.OTHER,
        elapsedEndMs: Long = 0L,
        endReason: SipEndReason? = null,
        locallyEnded: Boolean = false,
        disconnectCause: Int = DisconnectCause.REMOTE,
        mediaLost: Boolean = false,
        provisionalCodes: List<Int>? = null,
        waitMs: Long = 0L,
        localReasonText: String? = null,
    ): EndedLog {
        val durationSec = if (info.connectedAtMs > 0L && info.connectedElapsedMs > 0L) {
            // Monotonic stamp present: wall jumps cannot move the recorded duration.
            val monoSec = ((elapsedEndMs - info.connectedElapsedMs) / 1000L).coerceAtLeast(0L)
            if (elapsedEndMs < info.connectedElapsedMs) {
                // Reboot/uptime reset: the monotonic stamp is stale (elapsedNow
                // before the stamp), so fall back to the wall diff instead of
                // freezing at 0; the wall stamps survive a reboot (RTC).
                ((nowMs - info.connectedAtMs) / 1000L).coerceAtLeast(0L)
            } else {
                monoSec
            }
        } else if (info.connectedAtMs > 0L) {
            ((nowMs - info.connectedAtMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }

        val isIncoming = info.isIncoming
        val connected = info.connectedAtMs > 0L
        val neverConnected = !connected

        val direction: CallDirection
        val failed: Boolean
        var failureFields: CallFailureFields? = null
        var failureVerbatim: String? = null
        var failureReasonMain: String? = null
        var failureCodeLine: String? = null
        var outcome: CallOutcome? = null

        if (isIncoming) {
            // Incoming classification is unchanged (#34 / #532).
            direction = when {
                cause == EndedCause.LOCAL_DECLINE && !connected -> CallDirection.REJECTED
                !connected -> CallDirection.MISSED
                else -> CallDirection.INCOMING
            }
            failed = false
        } else {
            // Outgoing: failed / ended-early is FAILED, never normal OUTGOING.
            val isFinalResponse = endReason?.isFinalResponse == true
            // A peer final response (reject / busy / decline / remote cancel)
            // that is not our own locally-initiated end (#532 suppression).
            val peerFinalResponse = isFinalResponse && !locallyEnded
            // No-final-response timeout: an end reason with no final code on a
            // never-connected, not-locally-ended, not-media-lost outgoing call.
            val noFinalResponse = endReason != null && !isFinalResponse &&
                neverConnected && !locallyEnded && !mediaLost
            val telecomFailure = disconnectCause == DisconnectCause.ERROR ||
                disconnectCause == DisconnectCause.BUSY

            failed = peerFinalResponse || mediaLost || noFinalResponse || telecomFailure
            direction = if (failed) CallDirection.FAILED else CallDirection.OUTGOING

            if (failed) {
                val reasonHeader = endReason?.raw?.let { parseReasonHeader(it) }
                failureFields = CallFailureFields(
                    telecomCode = disconnectCause,
                    telecomDescription = localReasonText?.let(::boundedSipText)
                        ?.takeIf { it.isNotBlank() && !isFinalResponse },
                    sipStatus = endReason?.code,
                    // Peer text shown in Recents: same bound as the dialog
                    // (RFC 3261 §7.2: a reason phrase is one line).
                    sipPhrase = endReason?.phrase?.let(::boundedSipText)?.takeIf { it.isNotBlank() },
                    sipReasonProtocol = reasonHeader?.protocol?.let(::boundedSipText),
                    sipReasonCause = reasonHeader?.cause,
                    sipReasonText = reasonHeader?.text?.let(::boundedSipText),
                    provisionalOnly = noFinalResponse,
                    classKey = if (noFinalResponse) {
                        noFinalResponseClass(provisionalCodes ?: emptyList(), waitMs).classKey
                    } else null,
                    endedAtMs = nowMs,
                    // Outgoing branch only (incoming returned failed=false above).
                    isIncoming = false,
                    neverConnected = neverConnected,
                )
                failureVerbatim = CallFailureDisplay.verbatimRowText(
                    failureFields, CallTransportType.SIP
                )
                failureReasonMain = CallFailureDisplay.reasonMain(
                    failureFields, CallTransportType.SIP
                )
                failureCodeLine = CallFailureDisplay.codeLine(
                    failureFields, CallTransportType.SIP
                )
                outcome = CallOutcome.FAILED
            }
        }

        return EndedLog(
            direction = direction,
            durationSec = durationSec,
            isMissed = direction == CallDirection.MISSED,
            failureFields = failureFields,
            failureVerbatim = failureVerbatim,
            failureReasonMain = failureReasonMain,
            failureCodeLine = failureCodeLine,
            failed = failed,
            outcome = outcome,
        )
    }

    fun connected(
        current: UnifiedCallInfo?,
        callKey: String?,
        codecName: String,
        nowMs: Long,
        audioRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>,
        availableCaptureRoutes: Set<AudioRoute> = availableRoutes,
        elapsedNowMs: Long = 0L
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return null
        return current.copy(
            // Pending keeps the confirmed phase; a connect event is not hold confirmation.
            phase = when {
                current.holdPending -> current.phase
                current.localHold == LocalHoldState.HELD || current.remoteHold -> CallPhase.ON_HOLD
                else -> CallPhase.ACTIVE
            },
            connectedAtMs = current.connectedAtMs.takeIf { it > 0L } ?: nowMs,
            // #606 stamp-once: rebuilds (codec/unhold refreshes) carry the original
            // monotonic stamp. A call already wall-connected without a stamp keeps
            // the legacy wall path instead of stamping late (which would undercount).
            connectedElapsedMs = when {
                current.connectedElapsedMs > 0L -> current.connectedElapsedMs
                current.connectedAtMs > 0L -> 0L
                else -> elapsedNowMs
            },
            detailBadge = codecName,
            audioRoute = audioRoute,
            availableRoutes = availableRoutes,
            availableCaptureRoutes = availableCaptureRoutes
        )
    }

    /**
     * Remote hold only writes the remote source ([UnifiedCallInfo.remoteHold]) and
     * derives the phase from both sources. It never confirms or clears a local hold
     * request: a remote unhold must not resume a locally held call.
     */
    fun remoteHold(current: UnifiedCallInfo?, callKey: String?, onHold: Boolean): UnifiedCallInfo? {
        if (current == null) return null
        if (current.callId != callKey) return current
        return when (current.phase) {
            CallPhase.ACTIVE, CallPhase.ON_HOLD -> current.copy(
                remoteHold = onHold,
                // A pending local request keeps its confirmed phase until it resolves.
                phase = when {
                    current.holdPending -> current.phase
                    // UNCERTAIN may hide an accepted pause: never show it ACTIVE.
                    current.localHold == LocalHoldState.HELD ||
                        current.localHold == LocalHoldState.UNCERTAIN ||
                        onHold -> CallPhase.ON_HOLD
                    else -> CallPhase.ACTIVE
                }
            )
            // Remember early remote state until connected() confirms the call.
            CallPhase.INCOMING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING ->
                current.copy(remoteHold = onHold)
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
        // #50 early media: a negotiated-encryption report that arrives before
        // the answer means far-end media already flows, so the outcome
        // replaces CHECKING (plain -> CALL_UNENCRYPTED red banner, protected
        // -> PROTECTED in ownProtection); mark the call pre-answer once,
        // stickily.
        val preAnswer = current.connectedAtMs == 0L &&
            current.phase != CallPhase.ACTIVE && current.phase != CallPhase.ON_HOLD
        return current.copy(
            mediaEncryption = enc,
            encryptionVerified = verified,
            zrtpSasToken = sas,
            earlyMediaFlowing = current.earlyMediaFlowing || preAnswer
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

    /**
     * Sets mute to an explicit value (#599). No-op when already equal: an echo
     * of our own setMuted (Telecom reflecting the reverse-sync push back)
     * must not re-apply, re-publish or re-drive the engine — the toggle-loop
     * guard for the apply path.
     */
    fun setMute(current: UnifiedCallInfo?, muted: Boolean): UnifiedCallInfo? {
        val info = current ?: return null
        if (info.isMuted == muted) return null
        return info.copy(isMuted = muted)
    }

    /**
     * #1178 Telecom-mute forward decision for a SIP call: may a Telecom
     * mute-state delivery ([telecomMuted]) be applied to [info]?
     *
     * Acked-state semantics: [telecomAckedMuted] is true only while Telecom has
     * reported muted=true for this connection after our mute push (the reverse
     * sync's ack). While it is false, Telecom false is NOT trustworthy as an
     * unmute for a muted call — our push may have silently no-oped (unbound
     * InCallService), so applying it would forward-unmute a muted SIP call.
     *
     * Decision table:
     *  - info == null -> false (nothing to forward to).
     *  - telecomMuted == true -> true: genuine Telecom mute always applies
     *    (#599 headset/car/system); an echo of our own push is absorbed by
     *    [setMute]'s equal no-op.
     *  - telecomMuted == false && info.isMuted && !telecomAckedMuted -> false:
     *    suppress the forward-unmute (privacy fail-safe); the caller re-pushes
     *    our mute to re-establish the ack instead.
     *  - telecomMuted == false && info.isMuted && telecomAckedMuted -> true:
     *    genuine external unmute while our mute was acked still applies.
     *  - telecomMuted == false && !info.isMuted -> true: equal no-op path,
     *    [setMute]'s equal guard in applySipMute handles it (nothing changes).
     */
    fun shouldApplyTelecomMute(
        info: UnifiedCallInfo?,
        telecomMuted: Boolean,
        telecomAckedMuted: Boolean
    ): Boolean {
        val call = info ?: return false
        if (telecomMuted) return true
        if (!call.isMuted) return true
        // Telecom false while this call is muted: only trustworthy when Telecom
        // has acked our mute=true for it; otherwise suppress (privacy fail-safe).
        return telecomAckedMuted
    }

    /**
     * #1230 D1/D2 re-assert decision for one live SIP leg at a mute re-assert
     * push site (the SIM-answer funnel and the handler's suppressed re-push).
     * Pure seam: the coordinator executes the returned action, never both.
     *
     * Arms ([armed]) join per leg exactly as the funnel's guard reads them
     * (isMuted / raced flip blessing / ring snapshot / muted-since-ring latch);
     * [userUnmutedLongBefore] is that leg's genuine-unmute exclusion (its own
     * sipLastUnmuteApplyAtMs stamp entry, outside the answer window). While a
     * SIM call is answered/active ([simCallActive]) a service-wide push would
     * mute the SIM leg (#1230 D1), so the re-assert stays local; the Telecom
     * re-push is deferred until the SIM call ends and the gate reopens.
     *
     * Decision table:
     *  - !armed || userUnmutedLongBefore -> NONE: nothing to re-assert.
     *  - armed && simCallActive && legIsPrimary -> LOCAL_APPLY: re-assert the
     *    SIP mute locally through applySipMute(true) (info publish +
     *    engine.setMute; engine-global mic truth covers every live leg). The
     *    local apply must not fake Telecom's ack: telecomAckedMuted stays
     *    unchanged on this path.
     *  - armed && simCallActive && !legIsPrimary -> NONE per leg: the secondary
     *    leg rides the primary's engine-global local apply (its slot copy
     *    follows front toggles via the applySipMute sync, #1230 D2) and no
     *    per-leg push may fire while the gate is closed.
     *  - armed && !simCallActive -> TELECOM_PUSH: re-establish Telecom's
     *    mute=true through the connection push (the pre-#1230 seam, unchanged
     *    when no SIM call is answered).
     */
    enum class MuteReassertAction { NONE, LOCAL_APPLY, TELECOM_PUSH }

    fun decideMuteReassert(
        legIsPrimary: Boolean,
        armed: Boolean,
        userUnmutedLongBefore: Boolean,
        simCallActive: Boolean
    ): MuteReassertAction {
        if (!armed || userUnmutedLongBefore) return MuteReassertAction.NONE
        if (!simCallActive) return MuteReassertAction.TELECOM_PUSH
        return if (legIsPrimary) MuteReassertAction.LOCAL_APPLY else MuteReassertAction.NONE
    }

    /**
     * Whether a SIM answer may re-assert the mute of one live SIP leg (#1230).
     *
     * #1581: Telecom reports mute=false when any call is answered, also when
     * nothing was muted. That report ([flipBlessed]) alone therefore does not
     * say that this leg was muted. It counts only for a leg that was muted at
     * some point ([everUnmuted]: an unmute was applied to it), because a leg
     * whose mute was never lifted still reads [isMuted].
     */
    fun muteReassertArmed(
        isMuted: Boolean,
        flipBlessed: Boolean,
        everUnmuted: Boolean,
        mutedDuringSimRing: Boolean
    ): Boolean = isMuted || mutedDuringSimRing || (flipBlessed && everUnmuted)

    /**
     * #599: window (ms) after an artefact-causing event (hold/resume, dial,
     * second-call accept, answer, route change) during which a Telecom
     * false re-delivery is dropped as an artefact. Matches the answer
     * cooldown backstop ([AnswerFlipCooldown.WINDOW_MS]).
     */
    const val TELECOM_UNMUTE_ARTEFACT_WINDOW_MS: Long = 2000L

    /**
     * #599: whether a Telecom false (unmute) may forward to a currently
     * muted SIP call. The pre-existing evidence still applies first: a
     * genuine service-wide transition with Telecom's ack standing
     * ([telecomAckedMuted]) always applies. Otherwise the artefact-window
     * path: the last artefact-causing event must be older than the window
     * (null stamp = none recorded = window passed), AND the mute must be
     * trustworthy to lift on Telecom's word alone — either Telecom acked
     * our mute=true, or Telecom itself muted it ([muteOriginTelecom]:
     * headset/car/system mute, so its unmute is coherent). App-muted +
     * unacked stays dropped at any age (privacy fail-safe, #1178).
     */
    fun shouldApplyTelecomUnmute(
        telecomAckedMuted: Boolean,
        genuineServiceTransition: Boolean,
        muteOriginTelecom: Boolean,
        msSinceArtefactEvent: Long?,
        windowMs: Long = TELECOM_UNMUTE_ARTEFACT_WINDOW_MS
    ): Boolean {
        if (genuineServiceTransition && telecomAckedMuted) return true
        val windowPassed = msSinceArtefactEvent == null || msSinceArtefactEvent > windowMs
        return windowPassed && (telecomAckedMuted || muteOriginTelecom)
    }

    /**
     * Authorizes a local hold/resume and writes the pending display state.
     * A non-null result authorizes the engine request; nothing is published as
     * held/resumed until [confirmedLocalHold] runs on a matching confirmation.
     */
    fun hold(current: UnifiedCallInfo?, callId: String?, hold: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        if (current.phase != CallPhase.ACTIVE && current.phase != CallPhase.ON_HOLD) return null
        // isOnHold stays at the confirmed baseline for both directions: see UnifiedCallInfo.
        return when {
            hold && current.canHold -> current.copy(localHold = LocalHoldState.PENDING_HOLD)
            !hold && current.canResume -> current.copy(localHold = LocalHoldState.PENDING_RESUME)
            else -> null
        }
    }

    /**
     * #1580: whether the engine has confirmed the hold that Telecom now asks for.
     * A pending or uncertain hold is not enough: it can still be refused.
     */
    fun telecomHoldAlreadySatisfied(localHold: LocalHoldState): Boolean =
        localHold == LocalHoldState.HELD

    /** Publishes a confirmed local hold/resume. Remote hold is preserved. */
    fun confirmedLocalHold(
        current: UnifiedCallInfo?,
        callId: String?,
        hold: Boolean
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        // #57: mirror remoteHold's ended-phase guard — a late local signal
        // for an ended/disconnecting call must not resurrect it to ACTIVE.
        if (current.phase == CallPhase.ENDED || current.phase == CallPhase.IDLE ||
            current.phase == CallPhase.DISCONNECTING
        ) {
            return null
        }
        return current.copy(
            localHold = if (hold) LocalHoldState.HELD else LocalHoldState.IDLE,
            phase = if (hold || current.remoteHold) CallPhase.ON_HOLD else CallPhase.ACTIVE
        )
    }

    /**
     * Restores the last-confirmed local snapshot after an unconfirmed request.
     * Remote hold keeps its current value: expiry rolls back local only.
     */
    fun restoreHoldBaseline(current: UnifiedCallInfo?, baseline: HoldBaseline): UnifiedCallInfo? {
        if (current == null) return null
        val local = if (baseline.localHold) LocalHoldState.HELD else LocalHoldState.IDLE
        return current.copy(
            localHold = local,
            phase = if (local == LocalHoldState.HELD || current.remoteHold) {
                CallPhase.ON_HOLD
            } else {
                CallPhase.ACTIVE
            }
        )
    }

    /**
     * An engine accepted a local hold/resume but never confirmed it before the
     * pending request expired. The engine may already be in the accepted
     * direction, so the pre-request baseline is no longer safe to claim: an
     * accepted pause stays displayed as held and an accepted resume keeps the
     * last confirmed display. Remote hold is preserved untouched. A later
     * matching signal resolves it through [confirmedLocalHold].
     */
    fun holdUncertain(
        current: UnifiedCallInfo?,
        callId: String?,
        lastIssued: Boolean
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(
            localHold = LocalHoldState.UNCERTAIN,
            phase = if (lastIssued) CallPhase.ON_HOLD else current.phase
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

    /**
     * Issue #58 residual: SIP DTMF may only be transmitted to the intended
     * call while it is ACTIVE (primary or secondary leg), mirroring the
     * cellular path's STATE_ACTIVE gate. Identity alone (ringing, dialing,
     * incoming, held, ended-but-still-current snapshots) is not enough;
     * held-ness is additionally refused inside the engines. Returns the
     * matching call, or null when transmission must be refused.
     */
    fun dtmfTargetCall(
        primary: UnifiedCallInfo?,
        secondary: UnifiedCallInfo?,
        callId: String
    ): UnifiedCallInfo? {
        if (callId.isBlank()) return null
        val match = when (callId) {
            primary?.callId -> primary
            secondary?.callId -> secondary
            else -> return null
        }
        return match.takeIf { it.phase == CallPhase.ACTIVE }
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
        availableRoutes: Set<AudioRoute>,
        availableCaptureRoutes: Set<AudioRoute> = availableRoutes
    ): UnifiedCallInfo? {
        if (current == null) return null
        val routeChanged = current.audioRoute != audioRoute
        return if (routeChanged) {
            current.copy(
                audioRoute = audioRoute,
                availableRoutes = availableRoutes,
                availableCaptureRoutes = availableCaptureRoutes,
                confirmedAudioRoute = null,
                confirmedCaptureAudioRoute = null
            )
        } else {
            // #178 residual: even when the headline route is unchanged, a
            // confirmed side on a route that just left the available set
            // (e.g. Bluetooth disconnected) must not stay confirmed.
            // #178 F12: capture filters against the capture set, playback
            // against the playback set.
            current.copy(
                audioRoute = audioRoute,
                availableRoutes = availableRoutes,
                availableCaptureRoutes = availableCaptureRoutes,
                confirmedAudioRoute = current.confirmedAudioRoute?.takeIf { it in availableRoutes },
                confirmedCaptureAudioRoute =
                    current.confirmedCaptureAudioRoute?.takeIf { it in availableCaptureRoutes }
            )
        }
    }

    fun audioRouteUpdated(
        current: UnifiedCallInfo?,
        currentRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>,
        availableCaptureRoutes: Set<AudioRoute> = availableRoutes
    ): UnifiedCallInfo? {
        if (current == null) return null
        // #178 residual (second site): this Telecom-driven apply must follow
        // the same confirmed-route discipline as audioDevicesUpdated. A
        // changed route invalidates both confirmations, and an unchanged
        // route keeps only confirmations still in the available set, so a
        // framework BT->earpiece change cannot leave confirmed=BLUETOOTH.
        val routeChanged = current.audioRoute != currentRoute
        return if (routeChanged) {
            current.copy(
                audioRoute = currentRoute,
                availableRoutes = availableRoutes,
                availableCaptureRoutes = availableCaptureRoutes,
                confirmedAudioRoute = null,
                confirmedCaptureAudioRoute = null
            )
        } else {
            current.copy(
                audioRoute = currentRoute,
                availableRoutes = availableRoutes,
                availableCaptureRoutes = availableCaptureRoutes,
                confirmedAudioRoute = current.confirmedAudioRoute?.takeIf { it in availableRoutes },
                confirmedCaptureAudioRoute =
                    current.confirmedCaptureAudioRoute?.takeIf { it in availableCaptureRoutes }
            )
        }
    }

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
        // #178 defect 1: a report for a superseded request is stale and must
        // not rewind requestedAudioRoute (e.g. a late BT report after the
        // user switched to SPEAKER). A null recorded request has nothing to
        // be stale against, so it accepts the report as before.
        if (current.requestedAudioRoute != null && requested != current.requestedAudioRoute) return null
        // A side confirmed on a route no longer available (e.g. BT after a
        // disconnect removed it from availableRoutes) is not confirmed.
        // #178 F12: capture filters against the capture-availability set
        // (record-capable routes), playback against the playback set.
        val confirmedPlayback = playback?.takeIf { it in current.availableRoutes }
        val confirmedCapture = capture?.takeIf { it in current.availableCaptureRoutes }
        return current.copy(
            requestedAudioRoute = requested,
            confirmedAudioRoute = confirmedPlayback,
            confirmedCaptureAudioRoute = confirmedCapture
        )
    }

    /**
     * #831: whether a framework (Telecom echo) route report may skip the
     * engine dispatch because the wanted route is already the CONFIRMED
     * route and the platform communication device agrees with it.
     * Every dispatch re-applies devices and can restart streams, and
     * Telecom re-delivers the same CallAudioState repeatedly (ACTIVE,
     * mute-only flips, mask changes), so an echo for a settled route
     * must be a no-op. A dead Bluetooth comm device never counts as
     * active ([BluetoothAudioRoutePolicy.commDeviceMatchesRoute] is
     * false), so D1/D4 recovery keeps dispatching; an outstanding
     * different request or a route no longer available never skips.
     * Pure decision — the coordinator wires it only on the
     * framework-echo path; user taps always dispatch.
     */
    fun shouldSkipFrameworkRouteDispatch(
        current: UnifiedCallInfo?,
        wanted: AudioRoute,
        commDeviceIsBluetooth: Boolean
    ): Boolean {
        if (current == null) return false
        val confirmed = current.confirmedAudioRoute ?: return false
        if (wanted != confirmed) return false
        if (wanted !in current.availableRoutes) return false
        val requested = current.requestedAudioRoute
        if (requested != null && requested != wanted) return false
        return BluetoothAudioRoutePolicy.commDeviceMatchesRoute(wanted, commDeviceIsBluetooth)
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
        canSwitch: Boolean,
        codecName: String? = null
    ): VideoStateResult {
        if (current == null || current.callId != callKey) {
            return VideoStateResult(current, false, false, false, false)
        }
        val wasVideo = current.isVideoCall
        val nowVideo = local || remote
        // Issue #642: codec chip follows negotiated media after upgrade.
        val badgeUpdate = codecName?.takeIf { it.isNotBlank() }
        val updated = current.copy(
            isVideoCall = nowVideo,
            localVideoEnabled = local,
            remoteVideoEnabled = remote,
            incomingVideoOffer = incomingOffer,
            canSwitchCamera = canSwitch,
            detailBadge = badgeUpdate ?: current.detailBadge,
            // Media item (b): only working video clears a reported failure.
            // A rejection is followed by a StreamsRunning with video still
            // off, so clearing unconditionally would erase the banner in the
            // same turn it was raised.
            videoFailure = if (nowVideo) null else current.videoFailure,
            videoFailureDetail = if (nowVideo) null else current.videoFailureDetail
        )
        return VideoStateResult(
            info = updated,
            wasVideo = wasVideo,
            nowVideo = nowVideo,
            // #1160: never override a route the user picked this call.
            shouldUpgradeToSpeaker = nowVideo && !wasVideo && current.audioRoute == AudioRoute.EARPIECE &&
                !current.audioRouteChosenByUser,
            shouldNotify = nowVideo != wasVideo
        )
    }

    /**
     * Applies the user's video choice to [latest], the call as it is after the
     * engine was told. The engine can settle the change during that very call and
     * report the other side's video; writing back [chosen], made before, would
     * lose that report: the called side then showed "Video is off" for the rest
     * of the call although the picture was arriving (#819).
     */
    fun commitVideoChoice(latest: UnifiedCallInfo?, chosen: UnifiedCallInfo): UnifiedCallInfo? {
        if (latest == null || latest.callId != chosen.callId) return latest
        return latest.copy(
            localVideoEnabled = chosen.localVideoEnabled,
            isVideoCall = chosen.localVideoEnabled || latest.remoteVideoEnabled,
            incomingVideoOffer = chosen.incomingVideoOffer,
            videoFailure = chosen.videoFailure,
            videoFailureDetail = chosen.videoFailureDetail
        )
    }

    /**
     * #1211: an accepted remote upgrade claims the peer's picture optimistically
     * (the settled engine report may never re-fire on the answering side), but
     * the engine's own report stays authoritative once it arrives: never downgrade
     * a true report, only fill the pre-settle false.
     */
    fun acceptRemotePicture(current: UnifiedCallInfo?, callKey: String?, chosenRemote: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return current
        if (current.remoteVideoEnabled || !chosenRemote) return current
        return current.copy(remoteVideoEnabled = true)
    }

    data class ToggleVideoResult(
        val info: UnifiedCallInfo,
        val nextEnabled: Boolean,
        val shouldUpgradeToSpeaker: Boolean
    )

    fun toggleVideo(current: UnifiedCallInfo?, hasCameraPermission: Boolean): ToggleVideoResult? {
        val info = current ?: return null
        val nextEnabled = !info.localVideoEnabled
        // #49/#706/#532: honour the INVITE-pinned (or legacy live-domain) audio-only
        // verdict on mid-call video initiation. Disabling is never gated. Coordinator
        // pre-gates pinned calls before reaching this pure layer; this defence keeps
        // any future caller from sending a doomed video re-INVITE on a pinned call.
        if (nextEnabled && info.pinnedAudioOnlyProvider == true) return null
        if (nextEnabled && !hasCameraPermission) return null
        val updated = info.copy(
            localVideoEnabled = nextEnabled,
            isVideoCall = nextEnabled || info.remoteVideoEnabled,
            incomingVideoOffer = false,
            // Media item (b): a new attempt supersedes the previous failure.
            videoFailure = null,
            videoFailureDetail = null
        )
        return ToggleVideoResult(
            info = updated,
            nextEnabled = nextEnabled,
            // #1160: never override a route the user picked this call.
            shouldUpgradeToSpeaker = nextEnabled && info.audioRoute == AudioRoute.EARPIECE &&
                !info.audioRouteChosenByUser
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
        // #49/#706/#532: accepting a remote video upgrade on a pinned audio-only
        // call would send a doomed re-INVITE (provider 488). Decline (accept=false)
        // is never gated. Pure defence-in-depth; coordinator pre-gates pinned calls.
        if (accept && info.pinnedAudioOnlyProvider == true) return null
        val canAccept = accept && hasCameraPermission
        val updated = info.copy(
            incomingVideoOffer = false,
            localVideoEnabled = canAccept,
            isVideoCall = canAccept,
            // #1211: accepting the peer's video expects their picture even
            // before the engine settles (the settled report may never re-fire
            // on the answering side), so the optimistic snapshot claims the
            // remote picture instead of copying the pre-offer audio-only
            // state. A denied accept (no camera) declines video outright and
            // keeps the remote flag exactly as the engine left it.
            remoteVideoEnabled = if (canAccept) true else info.remoteVideoEnabled,
            // Media item (b): responding is a new attempt; the old failure
            // no longer describes it.
            videoFailure = null,
            videoFailureDetail = null
        )
        return VideoUpgradeResult(
            info = updated,
            canAccept = canAccept,
            // #1160: never override a route the user picked this call.
            shouldUpgradeToSpeaker = canAccept && info.audioRoute == AudioRoute.EARPIECE &&
                !info.audioRouteChosenByUser
        )
    }

    /**
     * #1211: the settled negotiated video chip ("opus / H264") from engine
     * stats, null while no video codec is negotiated or the audio label is
     * unavailable. Same expression as the onCallVideoStateChanged fallback so
     * the chip cannot drift between them (blank audio only skips the rewrite).
     */
    fun settledVideoChip(stats: SipCallStatsSnapshot): String? =
        stats.videoCodec.takeIf { it.isNotBlank() }?.takeIf { stats.audioCodec.isNotBlank() }
            ?.let { "${stats.audioCodec} / $it" }

    /**
     * #1211: writes the settled video chip onto [current] without touching any
     * other field. Null/mismatched call or an equal/blank chip returns the
     * info unchanged so stale rewrites are no-ops.
     */
    fun applySettledVideoChip(current: UnifiedCallInfo?, callKey: String?, chip: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return current
        if (chip.isNullOrBlank() || current.detailBadge == chip) return current
        return current.copy(detailBadge = chip)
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

    /**
     * Mirrors the coordinator's incoming-attach validation; [alreadyBound] is
     * a live binding to another connection. [engineLive] is the engine's own
     * live-incoming verdict (#55): the snapshot checks alone cannot see a
     * remote cancel/answer-elsewhere whose callback has not been processed
     * into the snapshot yet, so attach/ring requires it.
     */
    fun canAttachIncoming(
        current: UnifiedCallInfo?,
        callId: String,
        connectionCallId: String?,
        connectionAccountId: String,
        connectionIsIncoming: Boolean,
        alreadyBound: Boolean,
        engineLive: Boolean
    ): Boolean {
        if (callId.isBlank() || alreadyBound || current == null || !engineLive) return false
        if (current.callId != callId || current.phase != CallPhase.INCOMING) return false
        if (connectionCallId != callId || !connectionIsIncoming) return false
        return current.lineId == CallLineId.Sip(connectionAccountId)
    }

    /**
     * Issue #532: extract the SIP final-response code from an engine
     * ended-reason string ("SIP 488 Not Acceptable Here" from Linphone,
     * bare "488 ..." from baresip close text). Null when unparseable.
     * Delegates to the engine-neutral [SipEndReason] parser so the code
     * extraction cannot drift between its callers.
     */
    fun endedSipCode(reason: String): Int? = SipEndReason.parse(reason).code

    /**
     * Issue #532 remainder (a): the text triple handed to Telecom's
     * `Connection.setDisconnected` for a SIP call end. Pure Kotlin so the
     * decision - which SIP response text is presented, and when it is
     * suppressed - is host-testable; [VoipConnection.markDisconnected]
     * applies it and keeps the platform call.
     *
     * A null/blank [description] and [reason] means Telecom gets the plain
     * cause only (its existing `(REMOTE)`/`(LOCAL)` presentation).
     */
    data class TelecomDisconnectText(
        val label: String? = null,
        val description: String? = null,
        val reason: String? = null,
    )

    /**
     * #1212: engine-local termination texts worth showing verbatim when no
     * pending local end carried a reason — otherwise a mandatory-encryption
     * refusal surfaces as Telecom's empty text ("code 0"). These strings are
     * app-generated by the engines (never network free text); anything else
     * returns null and keeps the existing generic handling.
     */
    fun engineLocalReasonText(reason: String): String? =
        reason.takeIf {
            it == "unencrypted media rejected" ||
                it == "unexpected media encryption" ||
                it == "Media relay not established" ||
                it == "TURN media relay lost"
        }

    /**
     * Issue #532, layout per #833 (Steve+Shri): builds the Telecom
     * disconnect text from the engine's ended-reason text and an optional
     * locally-known reason.
     *
     * Only a final SIP response (3xx-6xx) carries SIP text. Field roles are
     * Android's, not ours - android.telecom.DisconnectCause: [label] is shown
     * where the call state normally is and is "expected to be relatively
     * small"; [description] is shown prominently; [reason] is "not intended
     * for display to the user and is used mainly for logging". So the #833
     * layout maps to: label = the code line (`SIP 503`, + `Q.850 34` when a
     * Reason header carried it), description = the reason phrase exactly as
     * received, reason = the code line.
     *
     * RFC 3261 §7.2: the reason phrase is the status-line text after the
     * code - shown as received, never paraphrased or synthesized from a
     * code table. RFC 3326 §2: a Reason header may carry the Q.850 cause;
     * RFC 3398 §7.2.4.1 maps Q.850 causes to SIP codes, so the suffix only
     * echoes a reported cause and never derives one from the SIP code. The
     * SIP `Server` header value is never copied into any field (#595 R4:
     * infrastructure identity, not the reason the network reported).
     *
     * A locally initiated end ([locallyEnded]: our hangup/decline) suppresses
     * the SIP text even when the engine still reports the network's final
     * response for it (487 for our CANCEL, a 4xx racing the hangup) - the
     * banner and the audio redial already do the same, and #833 does not
     * change this rule. A generic end falls back to [localReasonText];
     * when both fields stay blank the label is dropped too, because Telecom
     * ignores it in the single-argument form.
     */
    fun telecomDisconnectText(
        endReason: SipEndReason,
        localReasonText: String? = null,
        locallyEnded: Boolean = false
    ): TelecomDisconnectText {
        val local = localReasonText?.let(::boundedSipText)?.takeIf { it.isNotBlank() }
        val sipLine = endReason
            .takeIf { !locallyEnded && it.isFinalResponse }
            ?.let(::sipCodeLine)
        val sipPhrase = endReason
            .takeIf { !locallyEnded && it.isFinalResponse && sipLine != null }
            ?.phrase
            ?.let(::boundedSipText)
            ?.takeIf { it.isNotBlank() }
        if (sipLine == null) {
            if (local.isNullOrBlank()) return TelecomDisconnectText()
            return TelecomDisconnectText(description = local, reason = local)
        }
        return TelecomDisconnectText(
            label = sipLine,
            // Main line = the reason text as reported; with no phrase the
            // only reported text is the code line, never raw/server text.
            description = sipPhrase ?: sipLine,
            reason = sipLine
        )
    }

    /**
     * #833 small code line: `SIP <code>`, plus `Q.850 <cause>` only when an
     * RFC 3326 `Reason` header actually carried that cause.
     *
     * RFC 3398 §7.2.4.1 maps Q.850 causes to SIP status codes, but this only
     * echoes the reported cause - it never derives one from the SIP code. A
     * `Reason: SIP;cause=...` header is not a Q.850 cause and adds nothing.
     */
    private fun sipCodeLine(end: SipEndReason): String? {
        val code = end.code ?: return null
        // RFC 3326 §2: Reason: Q.850;cause=34 carries the PSTN cause.
        val q850 = parseReasonHeader(end.raw)
            ?.takeIf { it.protocol.equals("Q.850", ignoreCase = true) }
            ?.cause
        return if (q850 != null) "SIP $code · Q.850 $q850" else "SIP $code"
    }

    /**
     * One line, bounded: reason text is network- or user-supplied free text,
     * so neither length nor line breaks are taken from it. RFC 3261 §7.2
     * reason phrases end at CRLF; a shim may still append headers or control
     * characters, so every control character (C0/C1 including NEL), line or
     * paragraph separator and bidi override collapses to a space. The bound
     * counts code points, so truncation can never leave a lone surrogate in
     * the text handed to Telecom.
     */
    public fun boundedSipText(text: String): String {
        val clean = UNSAFE_DISPLAY_CHARS.replace(text, " ").trim()
        if (clean.codePointCount(0, clean.length) <= MAX_REASON_TEXT) return clean
        return clean.substring(0, clean.offsetByCodePoints(0, MAX_REASON_TEXT))
    }

    private const val MAX_REASON_TEXT = 120

    private val UNSAFE_DISPLAY_CHARS =
        Regex("""[\p{Cntrl}\u2028\u2029\u202A-\u202E\u2066-\u2069]""")

    /**
     * Issue #532: one-slot summary of the most recently ended SIP call, as
     * far as the coordinator honestly knows it. Every field is optional in
     * the wire form: a null means "not exposed for this end" and is omitted,
     * never filled with a guess. No peer address, account id, call id,
     * reason phrase or Server value is carried: the engine's ended text is
     * peer-controlled free text, so only its parsed numeric code is kept.
     *
     * The slot is process-lifetime most-recent: it is never cleared when a
     * new call starts. Consumers order it with [endedAtMs]/[endedElapsedMs]
     * instead of assuming it describes the live call.
     */
    data class CallEndSummary(
        /** Parsed SIP response code, from the engine's ended-reason text. */
        val code: Int? = null,
        /** True when the end was our own hangup/decline (CANCEL 487, race 4xx). */
        val locallyEnded: Boolean,
        /** Whether the call ever reached the connected state; null when unknown. */
        val connected: Boolean? = null,
        /** Whether the call was incoming; null when unknown. */
        val incoming: Boolean? = null,
        /** Whether the call was offered as video; null when unknown. */
        val video: Boolean? = null,
        /** Wall-clock end time (survives reboot; for ordering). */
        val endedAtMs: Long,
        /** Monotonic end time (elapsedRealtime; for duration math). */
        val endedElapsedMs: Long,
        /**
         * Request type of the recorded end: "invite" when the rejected request
         * was the initial INVITE (placement, never connected), "reinvite" for a
         * mid-call media re-INVITE rejection; null when unknown or not a peer
         * rejection. Coordinator-side call facts only - never engine free text.
         */
        val requestType: String? = null,
        /**
         * Media types rejected with this end (SDP m-line media, e.g. ["video"]
         * when the video offer was refused); null when unknown. Coordinator-side
         * call facts only - never fabricated when the data is absent.
         */
        val rejectedMedia: List<String>? = null,
    )

    /**
     * Issue #532: build the single-slot end summary from facts that already
     * exist at [UnifiedCallCoordinator.onCallEnded]. The engines do not report
     * request type or rejected m-lines through the ended-reason text, so the
     * structured fields are filled coordinator-side from the call facts that
     * are available here (see [seenEndRequestType]/[seenEndRejectedMedia]);
     * they stay null (absent on the wire) whenever the facts do not say.
     *
     * Privacy: only the numeric response code survives from the engine's
     * reason text. The phrase is peer/network-controlled free text that can
     * embed SIP headers, URIs or credentials, so it is never copied into the
     * summary (nor is the embedded Server value); the structured fields carry
     * coordinator-side call facts only, never engine free text.
     */
    fun callEndSummary(
        info: UnifiedCallInfo?,
        reason: String,
        locallyEnded: Boolean,
        endedAtMs: Long,
        endedElapsedMs: Long,
    ): CallEndSummary {
        val end = SipEndReason.parse(reason)
        val connected = info?.let { it.connectedAtMs > 0L }
        return CallEndSummary(
            code = end.code,
            locallyEnded = locallyEnded,
            connected = connected,
            incoming = info?.isIncoming,
            video = info?.isVideoCall,
            endedAtMs = endedAtMs,
            endedElapsedMs = endedElapsedMs,
            requestType = seenEndRequestType(end.code, connected, locallyEnded),
            rejectedMedia = seenEndRejectedMedia(end.code, info?.isVideoCall, locallyEnded),
        )
    }

    /**
     * Issue #532 acceptance #2: the request type of the recorded end -
     * "invite" when the rejected request was the initial INVITE (placement
     * rejection before the call ever connected), "reinvite" for a mid-call
     * media re-INVITE rejection on a connected call. Filled only when the
     * call facts say so: a locally ended call is never attributed (its code
     * is not a peer rejection), an unknown connected state stays null, and a
     * connected end outside the media-rejection class stays null rather
     * than guessed. Pure, coordinator-side call facts only.
     */
    fun seenEndRequestType(code: Int?, connected: Boolean?, locallyEnded: Boolean): String? {
        if (locallyEnded) return null
        val end = SipEndReason(code = code, phrase = "", server = null, raw = "")
        if (!end.isFinalResponse) return null
        return when (connected) {
            false -> "invite"
            true -> if (end.isMediaRejection) "reinvite" else null
            else -> null
        }
    }

    /**
     * Issue #532 acceptance #2: the media types rejected with this end -
     * ["video"] when the call offered video and the end is a media-negotiation
     * refusal (488/415/606). Only when the data is available; otherwise null
     * so the wire omits it - never a fabricated value.
     */
    fun seenEndRejectedMedia(code: Int?, video: Boolean?, locallyEnded: Boolean): List<String>? {
        if (locallyEnded) return null
        val end = SipEndReason(code = code, phrase = "", server = null, raw = "")
        if (video == true && end.isMediaRejection) return listOf("video")
        return null
    }

    /**
     * Issue #532: which tracked call (if any) a terminal callback may
     * describe. A callback whose key is no longer the primary or the
     * secondary leg is late or duplicate; summarizing it would overwrite a
     * newer end with older facts, so it is ignored. Engine tombstones are a
     * mitigation, not a coordinator-side guarantee.
     */
    fun endSummaryTarget(
        callKey: String,
        primary: UnifiedCallInfo?,
        secondary: UnifiedCallInfo?,
    ): UnifiedCallInfo? =
        primary?.takeIf { it.callId == callKey }
            ?: secondary?.takeIf { it.callId == callKey }

    /**
     * Issue #595 R4, layout per #833 (Steve+Shri): bounded, engine-neutral
     * detail for a refused video upgrade. Only a parsed SIP final response is
     * surfaced: main line = the reason phrase exactly as received
     * (RFC 3261 §7.2), code line = `SIP 488` plus `Q.850 n` when an
     * RFC 3326 Reason header carried that cause. The phrase is never
     * synthesized from a code table, and the embedded Server value is never
     * shown, so no server identity can reach the in-call banner. Null keeps
     * the existing generic notice.
     */
    fun videoUpgradeFailureDetail(reason: String?): SipFailureText? {
        val parsed = SipEndReason.parse(reason.orEmpty())
        if (!parsed.isFinalResponse) return null
        val codeLine = sipCodeLine(parsed) ?: return null
        val phrase = boundedSipText(parsed.phrase)
        return if (phrase.isBlank()) {
            SipFailureText(main = codeLine)
        } else {
            SipFailureText(main = phrase, code = codeLine)
        }
    }

    /**
     * Issue #532: a final SIP response (3xx-6xx) ended a never-connected
     * outgoing call, so the rejection reason should be shown to the user.
     * Busy-class responses keep their existing presentation (Telecom busy
     * semantics already cover them); a plain "call ended" text carries no
     * code and is not a rejection.
     */
    fun shouldSurfaceOutgoingRejection(
        info: UnifiedCallInfo?,
        reason: String,
        locallyEnded: Boolean = false
    ): Boolean {
        if (info == null) return false
        if (info.transportType != CallTransportType.SIP || info.isIncoming) return false
        if (info.connectedAtMs != 0L) return false
        // A locally-canceled/hung-up outgoing call can still carry the final
        // response the network generated for our CANCEL (typically 487), or a
        // late 4xx racing the hangup. That is our end, not a peer rejection:
        // never present it as "Call rejected".
        if (locallyEnded) return false
        val end = SipEndReason.parse(reason)
        return end.isFinalResponse && !end.isBusy
    }

    /**
     * Issue #532: the engine rejected a mid-call video upgrade, so the
     * optimistic toggle in [toggleVideo] must be reverted instead of leaving
     * the call screen claiming video. The audio call itself is untouched:
     * this never produces a terminal transition.
     */
    fun videoUpgradeFailed(
        current: UnifiedCallInfo?,
        callId: String?,
        previousLocalVideoEnabled: Boolean? = null,
        reason: String? = null
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        // Revert to the local flag captured before the optimistic toggle. The
        // remote flag is independent and must never be copied into local: a
        // remote-video call would otherwise re-claim the camera as ON right
        // after the engine refused the local upgrade (a subset regression
        // against main). No capture available -> OFF, the only state a
        // refused upgrade can leave behind.
        val local = previousLocalVideoEnabled ?: false
        return current.copy(
            localVideoEnabled = local,
            isVideoCall = local || current.remoteVideoEnabled,
            incomingVideoOffer = false,
            // Media item (b): the refused upgrade is surfaced as a banner
            // instead of a silent revert.
            videoFailure = VideoFailure.UPGRADE_REJECTED,
            // #595 R4: carry the SIP code the engine reported (if any) into
            // the notice; always overwritten so a previous reason cannot
            // outlive the rejection it described.
            videoFailureDetail = videoUpgradeFailureDetail(reason)
        )
    }

    /**
     * Media item (b): the engine reported a camera or remote-display problem
     * for [callId]. Stale keys never rewrite another call. The flag stays
     * until video works or a new attempt starts (see [videoState],
     * [toggleVideo], [respondToVideoUpgrade]).
     */
    fun videoFailure(
        current: UnifiedCallInfo?,
        callId: String?,
        failure: VideoFailure
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        // A camera/display failure carries no SIP reason: drop any detail
        // left by an earlier upgrade rejection instead of mislabelling it.
        return current.copy(videoFailure = failure, videoFailureDetail = null)
    }

    /**
     * Issue #1262: whether [info] is an outgoing video invite that the peer
     * refused with a media rejection (488/415/606). Follows the existing
     * classification exactly ([SipEndReason.isMediaRejection] plus the
     * never-connected outgoing video call facts); never re-invents parsing.
     * The line must stop offering video after such a refusal.
     */
    fun outgoingVideoInviteMediaRefused(
        info: UnifiedCallInfo?,
        reason: String,
        locallyEnded: Boolean
    ): Boolean {
        if (info == null || info.isIncoming || info.isConference) return false
        if (info.connectedAtMs != 0L) return false
        if (locallyEnded) return false
        if (!info.isVideoCall) return false
        return SipEndReason.parse(reason).isMediaRejection
    }

    /**
     * Issue #532: a never-connected outgoing VIDEO call rejected with
     * 488 gets exactly one automatic audio redial (same line/account via
     * the normal placement path, so encryption policy is unchanged).
     * Audio redials have isVideoCall=false and never re-enter this rule.
     *
     * b-fix3 disposition correction (Shri recorded, board a0f3468f):
     * DISABLED pending Steve OK - Shri decided NO automatic audio call after
     * a refused video (the 488 audio redial included). The gate stays false;
     * re-enable only with Steve's OK.
     */
    fun shouldRedialAudioAfterVideoReject(
        info: UnifiedCallInfo?,
        reason: String,
        locallyEnded: Boolean = false
    ): Boolean = false

    /**
     * Issue #532: providers that reject video outright (voip.ms serves
     * audio-only; video INVITEs get 488). Domain-only check on the stored
     * account domain (scheme/port/brackets stripped). Pure and total.
     *
     * Issue #49/#750: the implementation lives once in
     * [AudioOnlyProviderPolicy] (:core-model, re-exported by :sip-api) so
     * engines, :data persistence and the app evaluate the same policy; this
     * entry point stays for app/UI callers.
     */
    fun isAudioOnlyProviderDomain(domain: String?): Boolean =
        AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)

    /**
     * Issue #49: pin the audio-only-provider verdict at INVITE from the
     * engine snapshot. A snapshot carrying no verdict fails CLOSED
     * (audio-only, video denied) rather than falling back to the live
     * repository, which may have been edited while ringing. Null means
     * legacy: no snapshot was supplied, so the caller keeps the historical
     * repository read.
     */
    fun incomingPinnedAudioOnlyProvider(snapshot: IncomingAccountSnapshot?): Boolean? =
        snapshot?.let { it.audioOnlyProvider ?: true }

    /**
     * Issue #49: the answer-time audio-only verdict. A pinned verdict wins
     * and [legacyDomain] is never evaluated, so an account edited/deleted
     * during ringing cannot flip the answer policy. Only the legacy
     * no-snapshot path reads the repository domain.
     */
    fun answerIsAudioOnlyProvider(
        info: UnifiedCallInfo,
        legacyDomain: () -> String?
    ): Boolean = info.pinnedAudioOnlyProvider ?: isAudioOnlyProviderDomain(legacyDomain())

    /**
     * #49 fix: the pin fields a #840 slot-loss rebuild carries over from the
     * INVITE-published snapshot. Extracted as a pure seam (map in, fields
     * out) so the coordinator's rebuild can be verified host-side without an
     * Android runtime: it first checks `publishedPins[callKey]` and never
     * touches the live account repository.
     */
    data class RebuiltSipPins(
        val lineLabel: String,
        val videoEnabled: Boolean,
        val pinnedAudioOnlyProvider: Boolean,
        val mediaEncryption: SipMediaEncryption,
        val signalingEncrypted: Boolean,
    )

    /**
     * #49 fix: pins win when the INVITE record exists. A legacy record whose
     * `pinnedAudioOnlyProvider` is null also fails closed to true (video
     * denied) instead of re-reading the repository domain. With no record at
     * all, fail closed to the most restrictive values: the tracked
     * connection's account id as label, video off, audio-only provider true,
     * no encryption claimed.
     */
    fun rebuiltSipPins(
        publishedPins: Map<String, UnifiedCallInfo>,
        callKey: String,
        fallbackLabel: String
    ): RebuiltSipPins {
        val pinned = publishedPins[callKey]
        return if (pinned != null) {
            RebuiltSipPins(
                lineLabel = pinned.lineLabel,
                videoEnabled = pinned.videoEnabled,
                pinnedAudioOnlyProvider = pinned.pinnedAudioOnlyProvider ?: true,
                mediaEncryption = pinned.mediaEncryption,
                signalingEncrypted = pinned.signalingEncrypted,
            )
        } else {
            RebuiltSipPins(
                lineLabel = fallbackLabel,
                videoEnabled = false,
                pinnedAudioOnlyProvider = true,
                mediaEncryption = SipMediaEncryption.NONE,
                signalingEncrypted = false,
            )
        }
    }

    /**
     * Issue #750 Part B: video is sent only when it was asked for and the
     * account's Video switch is on. Declining or turning video off needs neither.
     */
    fun videoAllowed(accountVideoEnabled: Boolean, requested: Boolean): Boolean =
        requested && accountVideoEnabled

    /**
     * Issue #750 Part B: a mid-call video request the account's switch forbids.
     * A ringing call is not included: its offer is answered by answering.
     */
    fun shouldDeclineVideoOffer(info: UnifiedCallInfo, incomingVideoOffer: Boolean): Boolean =
        incomingVideoOffer && !info.videoEnabled && info.phase != CallPhase.INCOMING

    /**
     * Issue #750 Part B follow-up (B2): one auto-decline per incoming video
     * offer epoch. The engine can re-report the same offer (retransmit) after
     * the decline was already sent; [report] decides whether THIS report must
     * send the decline and returns the latch for the next report. The epoch
     * ends when the offer flag reports false again, so a genuinely new offer
     * is declined once more.
     */
    data class OfferDeclineLatch(val declined: Boolean = false) {
        fun report(incomingVideoOffer: Boolean, shouldDecline: Boolean): Pair<Boolean, OfferDeclineLatch> =
            when {
                !incomingVideoOffer -> false to OfferDeclineLatch(declined = false)
                shouldDecline && !declined -> true to OfferDeclineLatch(declined = true)
                else -> false to copy()
            }
    }

    fun shouldResetIncomingUiShown(shownForCallId: String?, endingCallKey: String?): Boolean =
        shownForCallId != null && shownForCallId == endingCallKey

    /**
     * Issue #55: glyph alerting is shared state, so ending/answering one call
     * may stop it only when no *other* leg is still ringing. Stopping it
     * unconditionally killed a newer/second incoming call's alerting.
     */
    fun shouldStopGlyphAfterCallEnds(
        endingCallId: String,
        active: UnifiedCallInfo?,
        secondary: UnifiedCallInfo?,
        cellular: UnifiedCallInfo? = null
    ): Boolean {
        val legs = listOfNotNull(active, secondary)
        // A silenced SIP call has no glyph of its own: it is the ringing SIM call's.
        val glyphIsCellular = cellular?.ringsAloud == true &&
            legs.any { it.callId == endingCallId && it.screenedSilent }
        return !glyphIsCellular && legs.none {
            it.callId != endingCallId && it.phase == CallPhase.INCOMING
        }
    }

    /**
     * Issue #754: media is expected only on a fully active, unheld call.
     * Hold (local, pending or remote) legitimately stops media - RTCP
     * behaviour while held is engine/PBX dependent - so the media-inactivity
     * watchdog pauses instead of deciding anything there.
     */
    fun mediaExpected(info: UnifiedCallInfo?): Boolean =
        info != null && info.phase == CallPhase.ACTIVE && !info.isOnHold && !info.holdPending

    /** The call with sound other than [watchedKey], for example after a swap (#819). */
    fun otherTalkingCall(watchedKey: String, vararg calls: UnifiedCallInfo?): UnifiedCallInfo? =
        calls.firstOrNull { it != null && it.callId != watchedKey && mediaExpected(it) }

    /**
     * #1227 follow-up: badge an ACTIVE call whose media went interrupted
     * (watchdog MEDIA_INTERRUPTED) with the connection-lost words while the
     * recovery window runs — previously only a log line, so the user saw a
     * frozen picture with no hint for up to the confirmation window.
     * Phase stays ACTIVE (media may still recover); null leaves state alone.
     */
    /**
     * #754 wording split: an RTP-only interruption (RTCP still arriving)
     * must not say "connection lost" — control packets prove the leg is up,
     * only the sound stopped. A no-RTP-and-no-RTCP interruption keeps the
     * connection-lost words. Final wording owned by shri-851 (#833/#864).
     */
    fun interruptedBadgeLabel(rtpOnlyInterrupt: Boolean, noSoundLabel: String, connectionLostLabel: String): String =
        if (rtpOnlyInterrupt) noSoundLabel else connectionLostLabel

    /**
     * #1227 F7: may the coordinator hang up immediately on a media-loss end,
     * or must the BYE be deferred? True only when the account presently
     * reports REGISTERED and its last transition INTO REGISTERED is fresh
     * (or was never observed since process start — registered before we
     * listened, which is no evidence of death). RFC 3261 section 12: the
     * dialog route set is only usable over a proven-fresh transport; a
     * stale REGISTERED snapshot over a silently dead socket would release
     * the dialog locally and the BYE could never be resent (section 15.1).
     */
    fun transportCountsAlive(
        registeredNow: Boolean,
        answered: Boolean,
        lastRegisteredTransitionMs: Long?,
        nowMs: Long,
        freshWindowMs: Long = REGISTRATION_FRESH_MS,
    ): Boolean {
        // #1227: send-time REGISTERED (answered=false) is not server-said;
        // it must not count the transport alive (BYE into a dead socket).
        if (!registeredNow || !answered) return false
        val last = lastRegisteredTransitionMs ?: return true
        val age = nowMs - last
        return age in 0..freshWindowMs
    }

    /** Freshness window for [transportCountsAlive]: 120 s. */
    const val REGISTRATION_FRESH_MS: Long = 120_000L

    /**
     * #1295: an engine/PBX-first end that arrives while the watchdog badge
     * is showing (MEDIA_INTERRUPTED on the watched call) with NO pending
     * local end (a user hang-up always records one) keeps the media-lost
     * reason instead of classifying as a plain outgoing end. Established
     * and recovery states do not qualify; neither do secondary legs (the
     * watchdog only ever watches the primary).
     */
    fun endedWhileInterrupted(
        hasPendingLocalEnd: Boolean,
        shownLabel: String?,
        connectionLostLabel: String,
    ): Boolean =
        !hasPendingLocalEnd && shownLabel == connectionLostLabel

    fun mediaInterrupted(current: UnifiedCallInfo?, callKey: String, label: String): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return null
        if (current.phase != CallPhase.ACTIVE) return null
        return current.copy(detailBadge = label)
    }

    /**
     * Issue #754: the call is still up but no RTP/RTCP arrived from the peer
     * for the whole inactivity window. Move the visible state to
     * DISCONNECTING with the "connection lost" label before the coordinator
     * ends the call through the normal hangup path. Null when the call is
     * gone or already ended (idempotent, stale-safe like the other
     * transitions).
     */
    fun mediaLost(current: UnifiedCallInfo?, callKey: String, label: String): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return null
        if (current.phase == CallPhase.ENDED || current.phase == CallPhase.DISCONNECTING) return null
        return current.copy(phase = CallPhase.DISCONNECTING, detailBadge = label)
    }

    /**
     * #1238: should the secondary leg take the front (active) slot?
     * The slot must always hold the talking call: End call, Hold and Mute
     * act on the front slot (#1056's swap promotes on confirmed swap; this
     * covers the other two ways the talking call changes — a second call
     * connecting while the first is held, and a held call resuming).
     * True only when the secondary is talking (ACTIVE) and the front call
     * is genuinely on hold; a conference front never promotes (its legs
     * are merged, not swapped), and a still-talking front wins ties.
     */
    fun shouldPromoteSecondary(primary: UnifiedCallInfo, secondary: UnifiedCallInfo): Boolean =
        secondary.phase == CallPhase.ACTIVE &&
            primary.phase == CallPhase.ON_HOLD &&
            !primary.isConference

    // #833 svc-e job 2: SIP no-final-response timeout honest class wiring.

    /** Advice for retrying a call that ended without a final SIP response. */
    enum class RetryAdvice { retryNow, retryLater, doNotRetry, unknown }

    /** Who is honestly to blame for a no-final-response end. */
    enum class Blame { network, farEnd, phone, app, none }

    /**
     * #833: honest class for an outgoing SIP call that ended with no final
     * response (3xx-6xx) ever received app-side. Fields only: wording stays
     * with the engine slice that owns verdict wording per mapping rows.
     */
    data class NoFinalResponseClass(
        val classKey: String,
        val lastProvisionalCodes: List<Int>,
        val waitDurationMs: Long,
        val retryAdvice: RetryAdvice,
        val blame: Blame,
        val provisionalOnly: Boolean = true,
    )

    /**
     * #833: mapping pinned from the research rows (INTERIM DRAFT per lane
     * ruling: wording templates PENDING-SHRI-RULING via #833 comment
     * 7924075973 - plumbing stays, wording/retry copy finalized only after
     * the ruling; classKey/enums here are contract keys, not user wording).
     * Observations come from app-side callbacks only (180 Ringing / 183 early
     * media); 100 Trying alone emits no callback, so absence is honest
     * "no ringing/early-media observed". blame is never phone/app for these
     * classes.
     */
    fun noFinalResponseClass(
        lastProvisionalCodes: List<Int>,
        waitDurationMs: Long,
    ): NoFinalResponseClass {
        val known = lastProvisionalCodes.filter { it == 180 || it == 183 }
        if (known.size != lastProvisionalCodes.size) return fallbackClass(lastProvisionalCodes, waitDurationMs)
        val ringing180 = 180 in lastProvisionalCodes
        val earlyMedia183 = 183 in lastProvisionalCodes
        val verdict = when {
            earlyMedia183 -> ClassVerdict("noFinal-earlyMedia", RetryAdvice.retryLater, Blame.network)
            ringing180 -> ClassVerdict("noFinal-180ringing", RetryAdvice.retryLater, Blame.farEnd)
            else -> ClassVerdict("noFinal-100only", RetryAdvice.retryLater, Blame.network)
        }
        return NoFinalResponseClass(
            classKey = verdict.classKey,
            lastProvisionalCodes = lastProvisionalCodes,
            waitDurationMs = waitDurationMs,
            retryAdvice = verdict.retryAdvice,
            blame = verdict.blame,
        )
    }

    /** Fallback class covers every detected end (acceptance: never-empty). */
    private fun fallbackClass(lastProvisionalCodes: List<Int>, waitDurationMs: Long): NoFinalResponseClass =
        NoFinalResponseClass(
            classKey = "noFinal-unknown",
            lastProvisionalCodes = lastProvisionalCodes,
            waitDurationMs = waitDurationMs,
            retryAdvice = RetryAdvice.retryLater,
            blame = Blame.network,
        )

    private data class ClassVerdict(val classKey: String, val retryAdvice: RetryAdvice, val blame: Blame)

    /**
     * #833 rule 3: honest provisional-only-end detection for an outgoing SIP
     * call. True (a class fires) iff every suppression is absent; finals
     * (3xx-6xx from the ended-reason text or an embedded Reason header cause)
     * are excluded, so remote declines (603/480), busy (486/600) and a remote
     * CANCEL->487 keep their existing #532 surfacing and are never reclassified.
     */
    fun isProvisionalOnlyEnd(
        info: UnifiedCallInfo?,
        reason: String,
        locallyEnded: Boolean,
        mediaLostEnd: Boolean,
    ): Boolean {
        if (info == null) return false
        if (info.transportType != CallTransportType.SIP || info.isIncoming) return false
        if (info.connectedAtMs != 0L) return false
        if (locallyEnded) return false
        if (mediaLostEnd) return false
        val end = SipEndReason.parse(reason)
        val finalCode = end.code?.takeIf { it in 300..699 }
            ?: parseReasonHeader(reason)?.cause?.takeIf { it in 300..699 }
        if (finalCode != null) return false
        return true
    }

    /**
     * #833 item 5 bridge: merge the class fields into the coordinator failure
     * slot's [CauseChain] (sip-api pure chain) as mapping-row vocabulary
     * strings. Identity stays out (no peer address, account or call id);
     * [endedAtMs] wall-clock only.
     */
    fun causeChainForNoFinalResponse(
        klass: NoFinalResponseClass,
        endedAtMs: Long,
    ): CauseChain = CauseChain(
        // RFC 3261 §21: 1xx are provisional responses, not final failures -
        // the last provisional code (e.g. 180 Ringing) is progress, never
        // presented as the failure code (sipStatus stays null here; the
        // observed provisionals stay in lastProvisionalCodes only).
        sipStatus = null,
        provisionalOnly = true,
        endedAtMs = endedAtMs,
        classKey = klass.classKey,
        lastProvisionalCodes = klass.lastProvisionalCodes,
        farSideRang = klass.lastProvisionalCodes.any { it == 180 || it == 183 },
        waitDurationMs = klass.waitDurationMs,
        retryAdvice = klass.retryAdvice.rowRetryAdvice(),
        blame = klass.blame.rowBlame(),
        // isProvisionalOnlyEnd (the only caller path) already requires an
        // outgoing, never-connected, not-locally-ended call.
        isIncoming = false,
        neverConnected = true,
    )
}

// Top-level aliases for the nested result types (same underlying types).
typealias RingingResult = SipCallTransitions.RingingResult
typealias EndedLog = SipCallTransitions.EndedLog
typealias VideoStateResult = SipCallTransitions.VideoStateResult
typealias ToggleVideoResult = SipCallTransitions.ToggleVideoResult
typealias VideoUpgradeResult = SipCallTransitions.VideoUpgradeResult

/** #833 svc-e: mapping-row retryAdvice vocabulary for the timeout class enums (INTERIM DRAFT rows, PENDING-SHRI-RULING). */
private fun SipCallTransitions.RetryAdvice.rowRetryAdvice(): String = when (this) {
    SipCallTransitions.RetryAdvice.retryNow -> "retry-now"
    SipCallTransitions.RetryAdvice.retryLater -> "retry-later"
    SipCallTransitions.RetryAdvice.doNotRetry -> "do-not-retry"
    SipCallTransitions.RetryAdvice.unknown -> "unknown"
}

/** #833 svc-e: mapping-row blame vocabulary for the timeout class enums. */
private fun SipCallTransitions.Blame.rowBlame(): String = when (this) {
    SipCallTransitions.Blame.network -> "network"
    SipCallTransitions.Blame.farEnd -> "far-end"
    SipCallTransitions.Blame.phone -> "phone"
    SipCallTransitions.Blame.app -> "app"
    SipCallTransitions.Blame.none -> "none"
}

/**
 * #754 F8a: the single interrupted-badge slot, keyed by callId.
 *
 * Remembers the badge value a call had before its interrupted badge was
 * shown (and the exact shown text) so clear can restore it. Keying by
 * callId is the leak guard: a slot left behind by a watchdog-ended call
 * must never restore its saved badge into the NEXT call, and a show for a
 * different call always starts a fresh slot. [reset] is called on
 * watchdog stop; [clear] on recovery/hold-pause. Pure, host-testable.
 */
internal class MediaInterruptedBadgeSlot {
    private var callId: String? = null
    private var badgeBefore: String? = null
    private var badgeShown: String? = null

    /** True while [id]'s interrupted badge is believed on screen. */
    fun isShownFor(id: String): Boolean = callId == id && badgeShown != null

    /** The exact badge text currently shown for [id], or null. */
    fun shownLabel(id: String): String? = if (callId == id) badgeShown else null

    /**
     * Record [label] as shown on call [id] (whose current badge is
     * [currentBadge]) and return the label to apply. A different call id
     * starts a fresh slot; the same call re-showing keeps its original
     * pre-interrupt badge.
     */
    fun show(id: String, currentBadge: String, label: String): String {
        if (callId != id) {
            callId = id
            badgeBefore = currentBadge
        }
        badgeShown = label
        return label
    }

    /**
     * Badge value to restore on call [id] showing [currentBadge], or null
     * to leave the badge unchanged. Always resets the slot when it belongs
     * to [id] (and drops a stale slot belonging to an ended call).
     */
    fun clear(id: String, currentBadge: String): String? {
        val restore = if (callId == id && badgeShown != null && currentBadge == badgeShown) {
            badgeBefore.orEmpty()
        } else {
            null
        }
        reset()
        return restore
    }

    /** Forget everything (watchdog stopped / call ended). */
    fun reset() {
        callId = null
        badgeBefore = null
        badgeShown = null
    }
}

/** Last-confirmed snapshot captured when a pending local hold request is minted. */
data class HoldBaseline(val localHold: Boolean, val remoteHold: Boolean, val phase: CallPhase)

/**
 * One coordinator-owned local hold/resume request. Engines stay token-free;
 * the coordinator correlates their callId-only callbacks by [token] and [attempt].
 */
data class PendingHold(
    val callId: String,
    val token: Long,
    var targetHold: Boolean,
    var attempt: Long,
    var lastIssued: Boolean?,
    var inFlight: Boolean,
    val baseline: HoldBaseline,
    /** Per-attempt timeout clock (#57): reset by every follow-up issue. */
    var startedAtMs: Long,
    /**
     * First local-hold signal received while [inFlight] (#57): engines may
     * confirm reentrantly inside the synchronous setHold call, before
     * [lastIssued] is tagged. Buffered so the confirmation is not lost.
     */
    var bufferedSignal: Boolean? = null
)

/** One engine operation issued for a [PendingHold]. */
data class HoldIssue(val callId: String, val token: Long, val attempt: Long, val hold: Boolean)

/** Result of a synchronous engine hold/resume call. */
sealed interface HoldOutcome {
    data object Accepted : HoldOutcome
    data class FollowUp(val issue: HoldIssue) : HoldOutcome
    data class Expired(val expiry: HoldExpiry) : HoldOutcome
    data object Dropped : HoldOutcome

    /** The engine confirmed reentrantly while the op was in flight (#57). */
    data class ConfirmedWhileInFlight(val hold: Boolean) : HoldOutcome
}

/**
 * A pending request resolved without a confirmation. A null [lastIssued]
 * restores [baseline]; otherwise the last issued direction is kept as
 * UNCERTAIN for a possible late confirmation.
 */
data class HoldExpiry(
    val callId: String,
    val token: Long,
    val baseline: HoldBaseline,
    val lastIssued: Boolean?
)

/** A local-hold state signal matched against the live token or an expired tombstone. */
sealed interface HoldSignalResult {
    data class Confirmed(val callId: String, val hold: Boolean, val late: Boolean) : HoldSignalResult
    data object Dropped : HoldSignalResult
}

/**
 * Coordinator-owned pending hold/resume tokens (issue #57). At most one engine
 * operation is in flight per call; a toggle while pending only moves [PendingHold.targetHold]
 * and a follow-up is issued with attempt+1 after the current one resolves.
 *
 * [elapsedMs] is the coordinator's existing time-source seam (see PendingSipOutgoing);
 * timeout scheduling stays with the coordinator (see SipEndRequests).
 */
internal class PendingHoldRequests(private val elapsedMs: () -> Long) {

    companion object {
        /**
         * Maintainer decision from hold-resume-design.md: 5 s covers typical
         * PBX/mobile RTT with margin while bounding wrong-UI time. The native op
         * is synchronous but the SIP final response is not.
         */
        const val CONFIRM_TIMEOUT_MS = 5_000L
    }

    private data class ExpiredHold(val token: Long, val attempt: Long, val lastIssued: Boolean)

    // Never cleared: a reused callId must not resurrect an old token.
    private val sequences = HashMap<String, Long>()
    private val pending = HashMap<String, PendingHold>()
    // Only the most recently expired token may be late-accepted, once, until call end.
    private val tombstones = HashMap<String, ExpiredHold>()

    fun pendingFor(callId: String): PendingHold? = pending[callId]

    /**
     * Mints a monotonic token and the first attempt for a call. The caller must
     * first [join] any live request: this replaces the map entry.
     */
    fun begin(callId: String, hold: Boolean, baseline: HoldBaseline): HoldIssue {
        val token = (sequences[callId] ?: 0L) + 1L
        sequences[callId] = token
        val request = PendingHold(
            callId = callId,
            token = token,
            targetHold = hold,
            attempt = 1L,
            lastIssued = null,
            inFlight = true,
            baseline = baseline,
            startedAtMs = elapsedMs()
        )
        pending[callId] = request
        return HoldIssue(callId, token, request.attempt, hold)
    }

    /**
     * Joins a toggle to the pending request. Returns a follow-up operation when none is
     * in flight and the target differs from the last issued operation; otherwise the join
     * waits for the in-flight operation (no second engine op).
     */
    fun join(callId: String, hold: Boolean): HoldIssue? {
        val request = pending[callId] ?: return null
        request.targetHold = hold
        if (request.inFlight || request.lastIssued == hold) return null
        return nextIssue(request, hold)
    }

    /** Tags the synchronous engine result with the token/attempt it was issued for. */
    fun onEngineResult(issue: HoldIssue, accepted: Boolean): HoldOutcome {
        val request = pending[issue.callId]
        if (request == null || request.token != issue.token || request.attempt != issue.attempt) {
            return HoldOutcome.Dropped
        }
        request.inFlight = false
        if (!accepted) return HoldOutcome.Expired(expire(request))
        request.lastIssued = issue.hold
        // #57: a confirmation that arrived reentrantly while in flight was
        // buffered by onLocalSignal; if it matches this attempt and the
        // target has not moved on, the request is already confirmed.
        if (request.bufferedSignal == issue.hold && request.targetHold == issue.hold) {
            pending.remove(issue.callId)
            return HoldOutcome.ConfirmedWhileInFlight(issue.hold)
        }
        request.bufferedSignal = null
        if (request.targetHold != issue.hold) {
            return HoldOutcome.FollowUp(nextIssue(request, request.targetHold))
        }
        return HoldOutcome.Accepted
    }

    /**
     * A local-hold signal. Only a signal matching the live attempt's last issued value
     * confirms; a late signal matching the most recently expired token is accepted once.
     * Remote hold never reaches this path.
     */
    fun onLocalSignal(callId: String, hold: Boolean): HoldSignalResult {
        val request = pending[callId]
        if (request != null) {
            if (request.inFlight) {
                // #57: reentrant confirmation during the synchronous engine
                // call. Buffer the first signal; onEngineResult resolves it
                // once lastIssued is tagged (previously dropped → UNCERTAIN).
                if (request.bufferedSignal == null) request.bufferedSignal = hold
                return HoldSignalResult.Dropped
            }
            if (request.lastIssued != hold) return HoldSignalResult.Dropped
            pending.remove(callId)
            return HoldSignalResult.Confirmed(callId, hold, late = false)
        }
        val latest = tombstones[callId] ?: return HoldSignalResult.Dropped
        if (latest.lastIssued != hold) return HoldSignalResult.Dropped
        tombstones.remove(callId)
        return HoldSignalResult.Confirmed(callId, hold, late = true)
    }

    /** Expires only the still-current token after the timeout has elapsed. */
    fun expireIfTimedOut(callId: String, token: Long, nowMs: Long): HoldExpiry? {
        val request = pending[callId] ?: return null
        if (request.token != token || nowMs - request.startedAtMs < CONFIRM_TIMEOUT_MS) return null
        return expire(request)
    }

    /** Call end/replacement: drop pending and tombstones without rollback. */
    fun drop(callId: String) {
        pending.remove(callId)
        tombstones.remove(callId)
    }

    private fun nextIssue(request: PendingHold, hold: Boolean): HoldIssue {
        request.attempt += 1L
        request.inFlight = true
        // #57: the confirm timeout is per attempt, not per token — a
        // follow-up issued near the deadline gets its own full window.
        request.startedAtMs = elapsedMs()
        request.bufferedSignal = null
        return HoldIssue(request.callId, request.token, request.attempt, hold)
    }

    private fun expire(request: PendingHold): HoldExpiry {
        pending.remove(request.callId)
        request.lastIssued?.let { issued ->
            tombstones[request.callId] = ExpiredHold(request.token, request.attempt, issued)
        }
        return HoldExpiry(request.callId, request.token, request.baseline, request.lastIssued)
    }
}
