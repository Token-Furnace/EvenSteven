package org.evensteven.phone.service.moonshine

/**
 * Tunables for the Moonshine captions backend (#834, DESIGN-B sections 6 and 7).
 *
 * Every threshold below is an ASSUMPTION taken from DESIGN-B, not a measured
 * device value: they are the inputs of the deterministic unit tests and are
 * calibrated from the first device runs. The chunk geometry is VERIFIED from
 * the moonshine-voice frontend (1280 samples = 80 ms at 16 kHz is the frame
 * multiple it consumes).
 */
data class MoonshineConfig(
    /** Frontend frame multiple: 1280 samples = 80 ms at 16 kHz. */
    val chunkSamples: Int = CHUNK_SAMPLES,
    val sampleRateHz: Int = SAMPLE_RATE_HZ,
    /**
     * Per-leg input queue: 50 x 80 ms = 4 s of headroom. DESIGN-B 6.1 had
     * 1.44 s, but measured on a Galaxy S20 with both sides speaking, single
     * analysis passes take up to 2.1 s although the leg keeps up on average:
     * one such pass overflowed the queue and paused the user's own side.
     */
    val queueCapacityChunks: Int = 50,
    /**
     * Extra per-leg pre-roll retained while the model is still loading (#834):
     * 20 s of audio on top of the steady capacity, so a cold load on a slower
     * phone does not silently eat the first seconds of the call. Audio beyond
     * this is evicted and surfaced as a `startup_overflow` gap.
     */
    val preRollCapacityMs: Long = 20_000,
    /**
     * Analysis-pass wall floor: `addAudioToStream` returns immediately when no
     * update is due; only calls at least this long count as an analysis pass for
     * RTF attribution (DESIGN-B 6.2, ASSUMPTION validated by the fake-clock
     * unit test).
     */
    val analysisMinWallMs: Long = 5,

    // ---- Energy gate (DESIGN-B 7) - ASSUMPTIONS to calibrate on device ----
    val gateOpenDbfs: Double = -45.0,
    val gateCloseDbfs: Double = -50.0,
    val gateHangoverMs: Long = 300,

    // ---- Keep-up detector (DESIGN-B 6.3) - ASSUMPTIONS ----
    /** RTF above this counts as "cannot keep up"; strict > so exactly 1.0 is not flagged. */
    val rtfTrigger: Double = 1.0,
    /** RTF below this clears the keep-up condition (hysteresis width 0.3). */
    val rtfClear: Double = 0.7,
    /** Sliding window over which pass RTF is summed. */
    val rtfWindowMs: Long = 2_000,
    /** The RTF condition must hold this long before it triggers. */
    val rtfSustainMs: Long = 2_000,
    /** Occupancy above this is part of the RTF trigger (a full queue means behind). */
    val occupancyTrigger: Double = 0.75,
    /** Occupancy below this is part of the clear condition. */
    val occupancyClear: Double = 0.25,
    /** Clear conditions must hold this long (3 s hysteresis hold). */
    val clearHoldMs: Long = 3_000,
    /** Overflow rate trigger: this many evicted chunks within [overflowWindowMs]. */
    val overflowEventsTrigger: Int = 5,
    /** ... or this much dropped audio within [overflowWindowMs]. */
    val overflowDroppedMsTrigger: Long = 500,
    val overflowWindowMs: Long = 2_000,
    /** Overflow clear: no overflow for this long. */
    val overflowClearMs: Long = 3_000,

    // ---- Pause / probe (DESIGN-B 6.3) - ASSUMPTIONS ----
    /** First wait between probes while paused; doubles while restarts fail. */
    val probeIntervalMs: Long = 3_000,
    /** Longest wait between probes: a paused leg never stops trying. */
    val probeIntervalMaxMs: Long = 30_000,
    /** A restart that lasted this long worked: the next pause starts with short waits again. */
    val stableRunMs: Long = 30_000,
    /** Failed engine calls without a working pass between them before the leg pauses. */
    val engineErrorsToPause: Int = 3,
    /** Probe length in 80 ms chunks (0.5 s: at or above the 200 ms analysis floor). */
    val probeChunks: Int = 8,
    /** Probe RTF below this counts as a good probe. */
    val probeRtfResume: Double = 0.7,
    /** Consecutive good probes required to leave PAUSED. */
    val probeGoodStreak: Int = 3,
    /**
     * While RESUMING, the clear conditions must be violated this long without
     * a break before the leg pauses again. The first pass on a fresh stream is
     * always slow, so judging a single pass made every resume fail.
     */
    val resumeViolationMs: Long = 3_000,

    // ---- Partial coalescing (DESIGN-B 6.2) - PROPOSED ----
    /** At most one partial per utterance per this interval (text changed only). */
    val partialMinIntervalMs: Long = 200,
    /** Suppress partials while the queue is above this occupancy (stale-partial flood). */
    val partialSuppressOccupancy: Double = 0.75,

    // ---- Seam discontinuity detection ----
    /**
     * A capture-time jump this much larger than the audio duration of the
     * previous chunk means the seam dropped/skipped audio between the two
     * (overflow, hold, mute span). ASSUMPTION: block timestamp granularity is
     * <= 20 ms, so 100 ms is well outside normal jitter.
     */
    val discontinuityMs: Long = 100,

    /** Decoder poll sleep when the queue is empty. */
    val pollMs: Long = 10,

    /**
     * Bound for the tail drain on call end: after this the remaining queued
     * audio is dropped with a `[gap]` and the open utterance flushed. As long
     * as the queue, so a leg that keeps up decodes all of it. It runs on the
     * caption threads: hanging up never waits for it.
     */
    val stopDrainBoundMs: Long = 4_000,
) {
    /** 80 ms in whole milliseconds. */
    val chunkMs: Long get() = chunkSamples * 1000L / sampleRateHz

    /** Chunks per second of audio. */
    val chunksPerSecond: Double get() = sampleRateHz.toDouble() / chunkSamples

    companion object {
        const val SAMPLE_RATE_HZ: Int = 16_000
        const val CHUNK_SAMPLES: Int = 1_280
    }
}
