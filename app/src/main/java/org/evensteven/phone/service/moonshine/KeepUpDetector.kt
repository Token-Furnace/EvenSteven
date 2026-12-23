package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.LegRtfSnapshot

/**
 * Per-leg keep-up detector (DESIGN-B 6.3).
 *
 * RTF is attributed to analysis passes only: `addAudioToStream` returns
 * immediately when an update is not due, and counting those calls would
 * inflate RTF exactly when the detector matters. The window RTF is
 * `sum(audioSec) / sum(wallSec)` over the passes of the last
 * [MoonshineConfig.rtfWindowMs]; detection needs the RTF condition sustained
 * for [MoonshineConfig.rtfSustainMs] AND occupancy above
 * [MoonshineConfig.occupancyTrigger], or an overflow-rate trigger.
 *
 * Clear conditions (used while RESUMING) are RTF below
 * [MoonshineConfig.rtfClear], occupancy below [MoonshineConfig.occupancyClear]
 * and no overflow for [MoonshineConfig.overflowClearMs], all held for
 * [MoonshineConfig.clearHoldMs]. All thresholds are ASSUMPTIONS from
 * DESIGN-B, to be calibrated on device.
 *
 * Not thread-safe: one instance per leg, used only on that leg's decoder
 * thread. The clock is injected for deterministic tests.
 */
class KeepUpDetector(
    private val config: MoonshineConfig = MoonshineConfig(),
    private val nowMs: () -> Long,
) {

    private class Pass(val atMs: Long, val audioSec: Double, val wallSec: Double)
    private class OverflowSample(val atMs: Long, val events: Int, val droppedMs: Long)

    private val passes = ArrayDeque<Pass>()
    private val overflows = ArrayDeque<OverflowSample>()

    /** Whole-call RTF report; the 2 s window below stays detection-only. */
    private val stats = RtfAccumulator()

    private var lastOverflowAtMs: Long = Long.MIN_VALUE

    private var rtfHighSinceMs: Long? = null
    private var clearSinceMs: Long? = null
    private var occupancy: Double = 0.0

    // ---- pass/window bookkeeping -------------------------------------------

    /** Records one decoder pass: audio fed since the previous pass and its wall time. */
    fun onPass(audioSec: Double, wallSec: Double) {
        // A zero-wall call buffered only; it is not a pass and must not
        // pollute the window sums (no div-by-zero either).
        if (wallSec <= 0.0 || audioSec <= 0.0) return
        stats.onPass(audioSec, wallSec)
        val now = nowMs()
        passes.addLast(Pass(now, audioSec, wallSec))
        prune(now)
    }

    /**
     * Call-to-date RTF report of this leg (aggregate, exact max, histogram
     * p50/p95), or null before the first analysis pass. Cheap atomic read of
     * published state - safe from any non-audio thread.
     */
    fun rtfSnapshot(): LegRtfSnapshot? = stats.snapshot()

    /** Current occupancy of the leg input queue (0..1). */
    fun onOccupancy(value: Double) {
        occupancy = value
    }

    /**
     * Feeds cumulative queue counters; deltas are timestamped so the overflow
     * rate is evaluated over a real 2 s window.
     */
    fun onOverflowSnapshot(totalEvents: Long, totalDroppedSamples: Long, sampleRateHz: Int) {
        val deltaEvents = (totalEvents - lastOverflowEvents).toInt()
        val deltaSamples = totalDroppedSamples - lastOverflowDroppedSamples
        lastOverflowEvents = totalEvents
        lastOverflowDroppedSamples = totalDroppedSamples
        if (deltaEvents > 0 || deltaSamples > 0) {
            val now = nowMs()
            lastOverflowAtMs = now
            overflows.addLast(
                OverflowSample(
                    atMs = now,
                    events = deltaEvents,
                    droppedMs = deltaSamples * 1000L / sampleRateHz,
                )
            )
            prune(now)
        }
    }

    /** Takes counters from before decoding began as the zero point: loss during the model load is not overload. */
    fun baselineOverflow(totalEvents: Long, totalDroppedSamples: Long) {
        lastOverflowEvents = totalEvents
        lastOverflowDroppedSamples = totalDroppedSamples
    }

    private var lastOverflowEvents = 0L
    private var lastOverflowDroppedSamples = 0L

    private fun prune(now: Long) {
        while (passes.isNotEmpty() && now - passes.first().atMs > config.rtfWindowMs) {
            passes.removeFirst()
        }
        while (overflows.isNotEmpty() && now - overflows.first().atMs > config.overflowWindowMs) {
            overflows.removeFirst()
        }
    }

    // ---- measurements ------------------------------------------------------

    /**
     * Window RTF over the passes of the last [MoonshineConfig.rtfWindowMs];
     * 0 with no passes. RTF here is the conventional real-time factor:
     * processing wall seconds per audio second (RTF > 1 = slower than real
     * time). DESIGN-B 6.3's formula text reads "audio / wall" but its
     * normative thresholds (> 1 pauses, < 0.7 clears, target <= 0.7) only
     * make sense in this direction, so the thresholds govern.
     */
    fun windowRtf(): Double {
        var audio = 0.0
        var wall = 0.0
        for (p in passes) {
            audio += p.audioSec
            wall += p.wallSec
        }
        return if (audio > 0.0) wall / audio else 0.0
    }

    fun occupancy(): Double = occupancy

    private fun eventsInWindow(): Int = overflows.sumOf { it.events }

    private fun droppedMsInWindow(): Long = overflows.sumOf { it.droppedMs }

    /**
     * Evaluates the RTF-sustained condition; call once per step to let the
     * sustained timer advance. True when RTF has stayed above the trigger for
     * the sustain window.
     */
    fun rtfSustained(): Boolean {
        val now = nowMs()
        prune(now)
        if (windowRtf() > config.rtfTrigger) {
            val since = rtfHighSinceMs ?: now.also { rtfHighSinceMs = it }
            return now - since >= config.rtfSustainMs
        }
        rtfHighSinceMs = null
        return false
    }

    fun overflowTriggered(): Boolean =
        eventsInWindow() >= config.overflowEventsTrigger ||
            droppedMsInWindow() >= config.overflowDroppedMsTrigger

    /** True when the leg must pause right now (evaluated in RUNNING/RESUMING). */
    fun shouldTrigger(): Boolean {
        val rtf = rtfSustained()
        return overflowTriggered() ||
            (rtf && occupancy > config.occupancyTrigger)
    }

    /**
     * Records a detection and resets the trigger state. Returns true when this
     * is a re-detection within the anti-flap window (2 detections in 10 s ->
     * the leg stays paused for the rest of the call, user-only resume).
     */
    fun noteDetection(): Boolean {
        val now = nowMs()
        detectionTimes.addLast(now)
        while (detectionTimes.isNotEmpty() && now - detectionTimes.first() > config.antiFlapWindowMs) {
            detectionTimes.removeFirst()
        }
        rtfHighSinceMs = null
        clearSinceMs = null
        passes.clear()
        return detectionTimes.size >= 2
    }

    private val detectionTimes = ArrayDeque<Long>()

    /**
     * Clear conditions without the hold: RTF below the clear threshold,
     * occupancy below its clear threshold and the overflow quiet period.
     * A RESUMING leg that violates them falls back to PAUSED.
     */
    fun clearConditionsMet(): Boolean {
        val now = nowMs()
        prune(now)
        val overflowQuiet =
            lastOverflowAtMs == Long.MIN_VALUE || now - lastOverflowAtMs >= config.overflowClearMs
        return windowRtf() < config.rtfClear &&
            occupancy < config.occupancyClear &&
            overflowQuiet
    }

    /**
     * Clear evaluation used in RESUMING: true when [clearConditionsMet] has
     * held for the hysteresis hold window.
     */
    fun shouldClear(): Boolean {
        if (!clearConditionsMet()) {
            clearSinceMs = null
            return false
        }
        val now = nowMs()
        val since = clearSinceMs ?: now.also { clearSinceMs = it }
        return now - since >= config.clearHoldMs
    }

    /** True when no overflow happened for the overflow clear window (resume gate). */
    fun overflowQuiet(): Boolean {
        val now = nowMs()
        prune(now)
        return overflows.isEmpty() &&
            (lastOverflowAtMs == Long.MIN_VALUE || now - lastOverflowAtMs >= config.overflowClearMs)
    }

    /** Leaves the paused episode: clears detection state (keeps the anti-flap record). */
    fun noteResumed() {
        rtfHighSinceMs = null
        clearSinceMs = null
    }

    /** True once the anti-flap window holds 2 detections. */
    fun isAntiFlapLocked(): Boolean {
        val now = nowMs()
        while (detectionTimes.isNotEmpty() && now - detectionTimes.first() > config.antiFlapWindowMs) {
            detectionTimes.removeFirst()
        }
        return detectionTimes.size >= 2
    }
}
