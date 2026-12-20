package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot

/**
 * Issue #754 Defect A: engine-neutral media-activity policy.
 *
 * Live evidence (2026-12-20): the far-end app was force-stopped mid-call and
 * this side stayed "in call" for 4m38s until a hand hangup. Own statistics
 * showed RX 0.0 kbps and frozen RX packets while TX kept counting; the PBX
 * legs stayed up. Nothing above the engines watched for the *absence* of
 * received media.
 *
 * This tracker is that policy, pure Kotlin: engines only report per-sample
 * RX evidence, and the verdict is computed here. Detection keys on absence
 * of received RTP **or** RTCP - never on packet size or rate - so sparse but
 * alive media stays ALIVE (issue #557: ARC off, fixed 20 ms ptime; silence,
 * comfort noise and DTX are legitimate). A held call is not monitored at
 * all ([pause]/[resume]): hold legitimately stops media, and whether RTCP
 * keeps flowing while held is engine/PBX dependent, so hold must never be
 * decided by a media clock.
 *
 * Honesty rule: an engine that cannot report RX evidence (baresip today -
 * no call stats in the pinned shim) yields [MediaActivityVerdict.UNSUPPORTED]
 * forever, never ALIVE. No evidence is never treated as good news.
 */
data class MediaActivitySample(
    /** Cumulative RTP packets received on the call, from the engine stats. */
    val rxPackets: Long,
    /** Cumulative RTP bytes received on the call, from the engine stats. */
    val rxBytes: Long,
    /** RTCP received recently (engine-specific signal, e.g. RTCP RX bandwidth > 0). */
    val rtcpActive: Boolean,
)

enum class MediaActivityVerdict {
    /** No call is being watched. */
    NOT_MONITORING,
    /** Media was received within the inactivity window (or the start grace is still running). */
    ALIVE,
    /** No RTP and no RTCP was received for the whole inactivity window. */
    STARVED,
    /** The engine gave no evidence at all; no detection claim can be made. */
    UNSUPPORTED,
}

/**
 * Sliding-window media-activity tracker.
 *
 * Time is monotonic milliseconds supplied by the caller
 * (`SystemClock.elapsedRealtime()` in the coordinator) so the policy is
 * deterministic and host-testable.
 *
 * Threshold defaults are justified in the #754 PR findings:
 * - [DEFAULT_INACTIVITY_WINDOW_MS] = 12 s: BASICS B6 requires a user-visible
 *   end within 30 s of far-end death; 12 s + 1 s sampling + hangup stays well
 *   inside it, while covering jitter-buffer drain, a transient network stall
 *   and a SIP re-INVITE media pause.
 * - [DEFAULT_START_GRACE_MS] = 5 s: media after "connected" still needs ICE /
 *   DTLS-SRTP / ACK before the first packet can arrive.
 */
class MediaActivityTracker(
    private val inactivityWindowMs: Long = DEFAULT_INACTIVITY_WINDOW_MS,
    private val startGraceMs: Long = DEFAULT_START_GRACE_MS,
) {
    private var armed = false
    private var monitoring = false
    private var monitoringSinceMs = 0L
    private var lastActivityMs: Long? = null
    private var baseline: MediaActivitySample? = null

    /** Begin watching a call at [nowMs] (monotonic). */
    fun start(nowMs: Long) {
        armed = true
        monitoring = true
        monitoringSinceMs = nowMs
        lastActivityMs = null
        baseline = null
    }

    /** Media is not expected (hold, remote hold, ...): decide nothing. */
    fun pause() {
        monitoring = false
        baseline = null
    }

    /** Media is expected again: the grace and window restart from [nowMs]. */
    fun resume(nowMs: Long) {
        if (!armed) return
        monitoring = true
        monitoringSinceMs = nowMs
        lastActivityMs = null
        baseline = null
    }

    /** Stop watching (call ended or engine changed). */
    fun stop() {
        armed = false
        monitoring = false
        baseline = null
        lastActivityMs = null
    }

    /**
     * Feed one sample. [sample] is null when the engine cannot report stats.
     * A sample counts as activity when any received-RTP counter advanced
     * (packets or bytes) or RTCP was received; everything else is absence.
     */
    fun onSample(nowMs: Long, sample: MediaActivitySample?): MediaActivityVerdict {
        if (!armed || !monitoring) return MediaActivityVerdict.NOT_MONITORING
        if (sample == null) return MediaActivityVerdict.UNSUPPORTED
        val previous = baseline
        baseline = sample
        if (previous == null) {
            // First sample: existing counters mean RX already happened; a
            // counter reset (lower value) is a fresh stream, not a dead one.
            if (sample.rxPackets > 0L || sample.rxBytes > 0L || sample.rtcpActive) {
                lastActivityMs = nowMs
            }
        } else {
            val advanced = sample.rxPackets > previous.rxPackets || sample.rxBytes > previous.rxBytes
            val reset = sample.rxPackets < previous.rxPackets || sample.rxBytes < previous.rxBytes
            if (advanced || reset || sample.rtcpActive) {
                lastActivityMs = nowMs
            }
        }
        val clockStartMs = lastActivityMs ?: (monitoringSinceMs + startGraceMs)
        return if (nowMs - clockStartMs >= inactivityWindowMs) {
            MediaActivityVerdict.STARVED
        } else {
            MediaActivityVerdict.ALIVE
        }
    }

    companion object {
        const val DEFAULT_INACTIVITY_WINDOW_MS: Long = 12_000L
        const val DEFAULT_START_GRACE_MS: Long = 5_000L
        /** Coordinator sampling cadence; also the detection granularity. */
        const val SAMPLE_INTERVAL_MS: Long = 1_000L
    }
}

/**
 * Engine-neutral mapping from the existing per-call stats snapshot to RX
 * evidence. RTP evidence is the monotonic packet/byte counters; RTCP
 * evidence is the RTCP RX bandwidth, which oRTP computes from a 1 s sliding
 * window and which therefore decays to 0 when no RTCP arrives. Engines that
 * cannot report stats never reach this mapping (their snapshot is null).
 */
fun SipCallStatsSnapshot.toMediaActivitySample(): MediaActivitySample = MediaActivitySample(
    rxPackets = packetsRecv.toLong(),
    rxBytes = bytesRecv.toLong(),
    rtcpActive = rtcpDownloadKbps > 0f,
)
