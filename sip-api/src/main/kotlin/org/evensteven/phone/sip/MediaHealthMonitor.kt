package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot

/**
 * Issue #754 Defect A: engine-neutral media connection-health policy.
 *
 * Live evidence (2026-12-20): the far-end app was force-stopped mid-call and
 * this side stayed "in call" for 4m38s until a hand hangup. Own statistics
 * showed RX 0.0 kbps and frozen RX packets while TX kept counting; the PBX
 * legs stayed up. Nothing above the engines watched for the *absence* of
 * received media.
 *
 * This monitor is that policy, pure Kotlin: engines only report per-sample
 * RX evidence, and the health state is computed here. Detection keys on
 * absence of received RTP **or** RTCP - never on packet size or rate - so
 * sparse but alive media stays healthy (issue #557: ARC off, fixed 20 ms
 * ptime). Comfort-noise/silence RTP counts as RTP activity. A peer using
 * DTX, an IVR waiting for input, or a voicemail recording may send RTCP with
 * no RTP for a long stretch; at this endpoint that is indistinguishable from
 * a dead peer behind a PBX that keeps sending its own RTCP, so the RTP-only
 * bound below is a finite, disclosed trade-off rather than a proof of death.
 * A held call is not monitored at all ([pause]/[resume]): hold legitimately
 * stops media, and whether RTCP keeps flowing while held is engine/PBX
 * dependent, so hold must never be decided by a media clock.
 *
 * A raw timer on one counter is not enough (red-team review §7.2): the model
 * separates an interruption from a confirmed loss. Media absence first moves
 * to [MediaHealthState.MEDIA_INTERRUPTED] (no hangup - a brief network
 * transition can recover), then to
 * [MediaHealthState.CONFIRMED_CONNECTION_LOSS] only after the longer
 * confirmation window. Only the confirmed state ends the call, and BASICS B6
 * (visible end within 30 s of far-end death) applies to that confirmed loss.
 *
 * Honesty rule: an engine that cannot report RX evidence (baresip today - no
 * call stats in the pinned shim) yields [MediaHealthState.UNSUPPORTED]
 * forever, never ESTABLISHED. No evidence is never treated as good news.
 */
data class MediaActivitySample(
    /**
     * Cumulative packets in the snapshot's primary received-RTP counter:
     * audio-stream packets for Linphone, audio+video aggregate for baresip
     * (its snapshot layer already sums both streams).
     */
    val rxPackets: Long,
    /** Cumulative RTP bytes received on the call, from the engine stats. */
    val rxBytes: Long,
    /** RTCP received recently (engine-specific signal, e.g. RTCP RX bandwidth > 0). */
    val rtcpActive: Boolean,
    /**
     * Cumulative received video-RTP packets when the engine reports the
     * video stream separately (Linphone `videoStream.packetsReceived`);
     * null when it does not. A change counts as RTP activity exactly like
     * [rxPackets], so a moving picture keeps a call whose audio RTP stopped
     * from being confirmed lost (#754 F6).
     */
    val videoRxPackets: Long? = null,
)

/**
 * #831 G1 per-second uplink debug figure. Emitted by the 1 s media sampler
 * ([MediaHealthMonitor]) next to its existing state; the three G1 fields
 * ([micEnabled], [microphoneMuted], [rtpSentDelta]) separate "the app sent
 * zeros" (mic flag/mute set) from "Android delivered zeros" (flags healthy,
 * zero payload), together with the sampler's existing RX evidence.
 *
 * Nullable fields mean "this engine did not report it" - never a fabricated
 * zero. [rtpSentDelta] is the cumulative `packetsSent` difference between
 * successive non-null stats snapshots: null on the first tick after
 * (re)start or when the snapshot is null, 0 when the engine sent no RTP in
 * the interval. A counter reset (lower value, e.g. new media stream) is
 * reported as a negative delta rather than clamped, so a reset cannot look
 * like zero sent RTP.
 */
data class MediaDebugFigure(
    val state: MediaHealthState,
    val rxPackets: Long?,
    val rxBytes: Long?,
    val rtcpActive: Boolean?,
    val micEnabled: Boolean?,
    val microphoneMuted: Boolean?,
    val rtpSentDelta: Long?,
) {
    /** One EvenStevenSip-style log line: plain token + `key=value` fields. */
    fun render(): String = buildString {
        append("sip_media_sample state=").append(state.name)
        append(" rxPackets=").append(rxPackets ?: "null")
        append(" rxBytes=").append(rxBytes ?: "null")
        append(" rtcpActive=").append(rtcpActive ?: "null")
        append(" micEnabled=").append(micEnabled ?: "null")
        append(" micMuted=").append(microphoneMuted ?: "null")
        append(" rtpSentDelta=").append(rtpSentDelta ?: "null")
    }
}

/**
 * Connection health of one call from the media point of view.
 *
 * [ESTABLISHED], [MEDIA_INTERRUPTED], [RECOVERY_IN_PROGRESS] and
 * [CONFIRMED_CONNECTION_LOSS] are the live progression;
 * [INTENTIONALLY_INACTIVE] (hold), [UNSUPPORTED] (engine without evidence) and
 * [NOT_MONITORING] (no call) are orthogonal.
 */
enum class MediaHealthState {
    /** No call is being watched. */
    NOT_MONITORING,
    /** Media is not expected right now (hold, remote hold, pending hold). */
    INTENTIONALLY_INACTIVE,
    /** Media was received within the interruption window. */
    ESTABLISHED,
    /** No RTP and no RTCP for the interruption window - not yet a loss. */
    MEDIA_INTERRUPTED,
    /** A packet arrived after an interruption; the next sample decides. */
    RECOVERY_IN_PROGRESS,
    /** No RTP and no RTCP for the confirmation window: end the call. */
    CONFIRMED_CONNECTION_LOSS,
    /** The engine gave no evidence at all; no detection claim can be made. */
    UNSUPPORTED,
}

/**
 * Sliding-window media connection-health monitor.
 *
 * Time is monotonic milliseconds supplied by the caller
 * (`SystemClock.elapsedRealtime()` in the coordinator) so the policy is
 * deterministic and host-testable.
 *
 * Threshold defaults are justified in the #754 PR findings:
 * - [DEFAULT_INTERRUPT_AFTER_MS] = 12 s: after this much media absence the call
 *   is interrupted (logged, no hangup). Covers jitter-buffer drain, a
 *   transient network stall and a SIP re-INVITE media pause.
 * - [DEFAULT_CONFIRM_LOSS_AFTER_MS] = 18 s: the recovery window is 6 s, and
 *   18 s + 1 s sampling + hangup stays inside BASICS B6's 30 s.
 * - [DEFAULT_CONFIRM_RTP_ONLY_AFTER_MS] = 180 s (#754, supersedes the 30 s
 *   first cut): RTCP arriving alone must not keep an answered, not-held call
 *   alive forever — a bridging PBX kept sending its own RTCP on the surviving
 *   leg after the far app died (measured 2026-12-24: RTCP-only for ~68 s,
 *   call ended at 85 s instead of ~18 s; on main the same shape was still up
 *   after 12 minutes). RTP absence therefore confirms at 180 s even while
 *   RTCP continues, but only once the peer has sent RTP at some point: a peer
 *   that never sent media (sendonly announcement) is not judged by this
 *   clock. 180 s exceeds the measured PBX RTCP tail and the lab silent-leg
 *   shapes under test (40 s silence turns, 60 s recording leg), while still
 *   bounding a dead peer in minutes; a living peer RTP-silent longer than
 *   that with RTCP alive (e.g. a very long voicemail recording) would still
 *   be cut — disclosed trade-off, with the 12 s warning shown first. RFC 3550
 *   section 6.4: RTCP reports are control traffic about the RTP session, not
 *   media. RFC 3550 section 6.3.1/6.4.1: DTX/comfort noise is negotiated
 *   session behaviour, not signalled to this monitor.
 * - [DEFAULT_START_GRACE_MS] = 5 s: media after "connected" still needs ICE /
 *   DTLS-SRTP / ACK before the first packet can arrive.
 */
class MediaHealthMonitor(
    private val interruptAfterMs: Long = DEFAULT_INTERRUPT_AFTER_MS,
    private val confirmLossAfterMs: Long = DEFAULT_CONFIRM_LOSS_AFTER_MS,
    private val startGraceMs: Long = DEFAULT_START_GRACE_MS,
    private val confirmRtpOnlyAfterMs: Long = DEFAULT_CONFIRM_RTP_ONLY_AFTER_MS,
) {
    init {
        require(confirmLossAfterMs > interruptAfterMs) {
            "the confirmation window must be longer than the interruption window"
        }
        require(confirmRtpOnlyAfterMs > interruptAfterMs) {
            "the RTP-only confirmation window must be longer than the interruption window"
        }
    }

    private var armed = false
    private var paused = false
    private var monitoringSinceMs = 0L
    private var lastActivityMs: Long? = null
    private var lastRtpActivityMs: Long? = null
    private var peerEverSentRtp = false
    private var interruptRtpOnly = false
    private var baseline: MediaActivitySample? = null
    private var state = MediaHealthState.NOT_MONITORING
    private var previousSentPackets: Long? = null
    private var lastDebugFigure: MediaDebugFigure? = null

    /** Current state without feeding a new sample. */
    fun state(): MediaHealthState = state

    /**
     * True when the current [MediaHealthState.MEDIA_INTERRUPTED] was reached
     * on the RTP-absence clock while the any-activity clock was still fresh
     * (RTCP arriving, RTP absent) — "connection lost" would be untrue then;
     * the coordinator badges "no sound from the other side" for this case
     * (#754 wording split). False for a no-RTP-and-no-RTCP interruption.
     */
    fun interruptedRtpOnly(): Boolean = interruptRtpOnly

    /** #831 G1 figure of the most recent [onDebugSnapshot]; null before/after reset. */
    fun lastDebugFigure(): MediaDebugFigure? = lastDebugFigure

    /**
     * #831 G1: build the per-second debug figure from the raw stats snapshot
     * of the same tick. Call right after [onSample] so [MediaDebugFigure.state]
     * is the state just decided. The RTP-sent delta comes from successive
     * snapshot.packetsSent values; a null snapshot yields all-null fields
     * (including the delta) and keeps the sent baseline, like the RX baseline.
     * First tick after start/resume has no delta; a counter reset yields a
     * negative delta, never a clamped zero.
     */
    fun onDebugSnapshot(snapshot: SipCallStatsSnapshot?): MediaDebugFigure {
        val figure = if (snapshot == null) {
            MediaDebugFigure(
                state = state,
                rxPackets = null,
                rxBytes = null,
                rtcpActive = null,
                micEnabled = null,
                microphoneMuted = null,
                rtpSentDelta = null,
            )
        } else {
            val previousSent = previousSentPackets
            val sent = snapshot.packetsSent.toLong()
            previousSentPackets = sent
            MediaDebugFigure(
                state = state,
                rxPackets = snapshot.packetsRecv.toLong(),
                rxBytes = snapshot.bytesRecv.toLong(),
                rtcpActive = snapshot.rtcpDownloadKbps > 0f || snapshot.rtcpRecent,
                micEnabled = snapshot.micEnabled,
                microphoneMuted = snapshot.microphoneMuted,
                rtpSentDelta = if (previousSent != null) sent - previousSent else null,
            )
        }
        lastDebugFigure = figure
        return figure
    }

    /** Begin watching a call at [nowMs] (monotonic). */
    fun start(nowMs: Long) {
        armed = true
        paused = false
        monitoringSinceMs = nowMs
        lastActivityMs = null
        lastRtpActivityMs = null
        peerEverSentRtp = false
        interruptRtpOnly = false
        baseline = null
        previousSentPackets = null
        lastDebugFigure = null
        state = MediaHealthState.ESTABLISHED
    }

    /** Media is not expected (hold, remote hold, ...): decide nothing. */
    fun pause() {
        paused = true
        interruptRtpOnly = false
        baseline = null
        previousSentPackets = null
        lastDebugFigure = null
        state = MediaHealthState.INTENTIONALLY_INACTIVE
    }

    /** Media is expected again: the grace and windows restart from [nowMs]. */
    fun resume(nowMs: Long) {
        if (!armed) return
        paused = false
        monitoringSinceMs = nowMs
        lastActivityMs = null
        lastRtpActivityMs = null
        peerEverSentRtp = false
        interruptRtpOnly = false
        baseline = null
        previousSentPackets = null
        lastDebugFigure = null
        state = MediaHealthState.ESTABLISHED
    }

    /** Stop watching (call ended or engine changed). */
    fun stop() {
        armed = false
        paused = false
        baseline = null
        previousSentPackets = null
        lastDebugFigure = null
        lastActivityMs = null
        lastRtpActivityMs = null
        peerEverSentRtp = false
        interruptRtpOnly = false
        state = MediaHealthState.NOT_MONITORING
    }

    /**
     * Feed one sample. [sample] is null when the engine cannot report stats.
     * A sample counts as activity when any received-RTP counter advanced
     * (packets or bytes) or RTCP was received; everything else is absence.
     */
    fun onSample(nowMs: Long, sample: MediaActivitySample?): MediaHealthState {
        if (!armed) return MediaHealthState.NOT_MONITORING
        if (paused) return MediaHealthState.INTENTIONALLY_INACTIVE
        if (sample == null) {
            // Keep the internal state truthful for state() readers; the loss
            // clock is untouched, so a null gap neither erases progress nor
            // grants extra time (attack seat D-2/D-3).
            state = MediaHealthState.UNSUPPORTED
            return MediaHealthState.UNSUPPORTED
        }
        val previous = baseline
        baseline = sample
        // RTP activity only: received counters advanced (a decrease is a
        // fresh stream after restart, also activity). RTCP alone is NOT
        // RTP activity (#754): a bridging PBX keeps sending its own RTCP on
        // the surviving leg after the far app dies, which masked a peer
        // crash for 85 s on 2026-12-24 (measured). Video packets count
        // exactly like audio packets (#754 F6): the primary counter is
        // audio-only on Linphone, so a call whose audio RTP stopped while
        // video keeps flowing must not age the RTP clock.
        val audioAdvanced = if (previous == null) {
            sample.rxPackets > 0L || sample.rxBytes > 0L
        } else {
            sample.rxPackets != previous.rxPackets || sample.rxBytes != previous.rxBytes
        }
        val videoAdvanced = when {
            previous == null -> (sample.videoRxPackets ?: 0L) > 0L
            previous.videoRxPackets == null -> (sample.videoRxPackets ?: 0L) > 0L
            sample.videoRxPackets == null -> false
            else -> sample.videoRxPackets != previous.videoRxPackets
        }
        val rtpAdvanced = audioAdvanced || videoAdvanced
        if (rtpAdvanced) {
            interruptRtpOnly = false
            peerEverSentRtp = true
            lastRtpActivityMs = nowMs
            lastActivityMs = nowMs
            state = if (state == MediaHealthState.MEDIA_INTERRUPTED) {
                // RTP after an interruption: possible recovery, decided by
                // the next sample. The loss clocks restart here.
                MediaHealthState.RECOVERY_IN_PROGRESS
            } else {
                MediaHealthState.ESTABLISHED
            }
            return state
        }
        if (sample.rtcpActive) {
            // Control traffic only: refreshes the any-activity clock (a peer
            // that never sent RTP — sendonly announcement — stays alive on
            // RTCP alone) but never the RTP clock.
            lastActivityMs = nowMs
        }
        val clockStartMs = monitoringSinceMs + startGraceMs
        val anyElapsedMs = nowMs - (lastActivityMs ?: clockStartMs)
        val rtpElapsedMs = if (peerEverSentRtp) {
            nowMs - (lastRtpActivityMs ?: clockStartMs)
        } else {
            0L
        }
        state = when {
            anyElapsedMs >= confirmLossAfterMs -> MediaHealthState.CONFIRMED_CONNECTION_LOSS
            rtpElapsedMs >= confirmRtpOnlyAfterMs -> MediaHealthState.CONFIRMED_CONNECTION_LOSS
            anyElapsedMs >= interruptAfterMs || rtpElapsedMs >= interruptAfterMs ->
                MediaHealthState.MEDIA_INTERRUPTED
            else -> MediaHealthState.ESTABLISHED
        }
        interruptRtpOnly = state == MediaHealthState.MEDIA_INTERRUPTED &&
            rtpElapsedMs >= interruptAfterMs && anyElapsedMs < interruptAfterMs
        return state
    }

    companion object {
        const val DEFAULT_INTERRUPT_AFTER_MS: Long = 12_000L
        const val DEFAULT_CONFIRM_LOSS_AFTER_MS: Long = 18_000L
        const val DEFAULT_START_GRACE_MS: Long = 5_000L
        const val DEFAULT_CONFIRM_RTP_ONLY_AFTER_MS: Long = 180_000L
        /** Coordinator sampling cadence; also the detection granularity. */
        const val SAMPLE_INTERVAL_MS: Long = 1_000L
    }
}

/**
 * Engine-neutral mapping from the existing per-call stats snapshot to RX
 * evidence. RTP evidence is the monotonic packet/byte counters; RTCP
 * evidence is either the RTCP RX bandwidth (oRTP computes it from a 1 s
 * sliding window, so it decays to 0 when no RTCP arrives) or
 * [SipCallStatsSnapshot.rtcpRecent] for engines that can only prove a new
 * RTCP report was observed. Engines that cannot report stats never reach
 * this mapping (their snapshot is null).
 */
fun SipCallStatsSnapshot.toMediaActivitySample(): MediaActivitySample = MediaActivitySample(
    rxPackets = packetsRecv.toLong(),
    rxBytes = bytesRecv.toLong(),
    rtcpActive = rtcpDownloadKbps > 0f || rtcpRecent,
    videoRxPackets = videoStream?.packetsReceived,
)
