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
 * ptime; silence, comfort noise and DTX are legitimate). A held call is not
 * monitored at all ([pause]/[resume]): hold legitimately stops media, and
 * whether RTCP keeps flowing while held is engine/PBX dependent, so hold must
 * never be decided by a media clock.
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
    /** Cumulative RTP packets received on the call, from the engine stats. */
    val rxPackets: Long,
    /** Cumulative RTP bytes received on the call, from the engine stats. */
    val rxBytes: Long,
    /** RTCP received recently (engine-specific signal, e.g. RTCP RX bandwidth > 0). */
    val rtcpActive: Boolean,
)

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
 * - [DEFAULT_START_GRACE_MS] = 5 s: media after "connected" still needs ICE /
 *   DTLS-SRTP / ACK before the first packet can arrive.
 */
class MediaHealthMonitor(
    private val interruptAfterMs: Long = DEFAULT_INTERRUPT_AFTER_MS,
    private val confirmLossAfterMs: Long = DEFAULT_CONFIRM_LOSS_AFTER_MS,
    private val startGraceMs: Long = DEFAULT_START_GRACE_MS,
) {
    init {
        require(confirmLossAfterMs > interruptAfterMs) {
            "the confirmation window must be longer than the interruption window"
        }
    }

    private var armed = false
    private var paused = false
    private var monitoringSinceMs = 0L
    private var lastActivityMs: Long? = null
    private var baseline: MediaActivitySample? = null
    private var state = MediaHealthState.NOT_MONITORING

    /** Current state without feeding a new sample. */
    fun state(): MediaHealthState = state

    /** Begin watching a call at [nowMs] (monotonic). */
    fun start(nowMs: Long) {
        armed = true
        paused = false
        monitoringSinceMs = nowMs
        lastActivityMs = null
        baseline = null
        state = MediaHealthState.ESTABLISHED
    }

    /** Media is not expected (hold, remote hold, ...): decide nothing. */
    fun pause() {
        paused = true
        baseline = null
        state = MediaHealthState.INTENTIONALLY_INACTIVE
    }

    /** Media is expected again: the grace and windows restart from [nowMs]. */
    fun resume(nowMs: Long) {
        if (!armed) return
        paused = false
        monitoringSinceMs = nowMs
        lastActivityMs = null
        baseline = null
        state = MediaHealthState.ESTABLISHED
    }

    /** Stop watching (call ended or engine changed). */
    fun stop() {
        armed = false
        paused = false
        baseline = null
        lastActivityMs = null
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
        val active = if (previous == null) {
            // First sample: existing counters mean RX already happened; a
            // counter reset (lower value) is a fresh stream, not a dead one.
            sample.rxPackets > 0L || sample.rxBytes > 0L || sample.rtcpActive
        } else {
            sample.rxPackets > previous.rxPackets || sample.rxBytes > previous.rxBytes ||
                sample.rxPackets < previous.rxPackets || sample.rxBytes < previous.rxBytes ||
                sample.rtcpActive
        }
        if (active) {
            lastActivityMs = nowMs
            state = if (state == MediaHealthState.MEDIA_INTERRUPTED) {
                // A packet after an interruption: possible recovery, decided
                // by the next sample. The loss clock restarts here - a peer
                // that still sends anything is not a BASICS B6 far-end death.
                MediaHealthState.RECOVERY_IN_PROGRESS
            } else {
                MediaHealthState.ESTABLISHED
            }
            return state
        }
        val clockStartMs = lastActivityMs ?: (monitoringSinceMs + startGraceMs)
        val elapsedMs = nowMs - clockStartMs
        state = when {
            elapsedMs >= confirmLossAfterMs -> MediaHealthState.CONFIRMED_CONNECTION_LOSS
            elapsedMs >= interruptAfterMs -> MediaHealthState.MEDIA_INTERRUPTED
            else -> MediaHealthState.ESTABLISHED
        }
        return state
    }

    companion object {
        const val DEFAULT_INTERRUPT_AFTER_MS: Long = 12_000L
        const val DEFAULT_CONFIRM_LOSS_AFTER_MS: Long = 18_000L
        const val DEFAULT_START_GRACE_MS: Long = 5_000L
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
)
