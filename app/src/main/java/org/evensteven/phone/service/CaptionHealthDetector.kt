package org.evensteven.phone.service

import org.evensteven.phone.sip.PcmTapDirection

/**
 * One "speech was clearly present but no text came out" alarm for one leg
 * (#834). [windowStartMs]/[windowEndMs] are on the capture clock
 * (elapsedRealtime-based chunk timestamps); the caller re-bases them to
 * call-relative tMs for the event stream.
 *
 * [rmsDbfs] is the loudest chunk level seen in the window; [droppedMs] and
 * [gapCount] are the audio loss reported by seam gaps since the window
 * started. They explain the alarm, they are not proof of its cause.
 */
data class LegAudioHealthAlarm(
    val direction: PcmTapDirection,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val rmsDbfs: Float,
    val droppedMs: Long,
    val gapCount: Int,
)

/**
 * Engine-agnostic caption audio-health detector (#834, Steve 2026-12-22).
 *
 * It sits at the pipeline level, next to the PCM drain, so it works
 * identically for PUSH backends (Moonshine) and PULL backends (ML Kit): it
 * only consumes the 16 kHz chunks and gap events every path already produces,
 * plus caption text events. It never touches a backend.
 *
 * Rule (per leg): after [sustainMs] of continuous speech energy with no text
 * emitted for that leg since the speech run started, alarm ONCE with level and
 * loss. The episode stays alarmed - through silence and later speech - and
 * re-arms only on the next text event. This is an INVESTIGATE signal, never
 * proof that audio is garbled: an engine can return nothing on good audio.
 *
 * Sustain is measured in SAMPLES, not wall time: drain chunks are always
 * 16 kHz, so a sample count is the audio duration itself - immune to arrival
 * jitter, test pacing and the PULL writer having no timestamps. [atMs] is
 * used only to place the reported window.
 *
 * Hysteresis: a chunk at or above [openDbfs] is speech; at or below
 * [closeDbfs] ends the run; in between the previous state is kept.
 *
 * Constants are ASSUMPTIONS (same family as the Moonshine energy gate) to be
 * calibrated on device; every one is a constructor parameter so tests pin the
 * behavior with a fake clock.
 *
 * Threading: state is guarded by [lock] because NEAR and FAR drain on
 * different threads and text/gap events arrive from decoder threads; the
 * alarm callback runs OUTSIDE the lock (the pipeline consults the store for
 * the call-relative window there).
 */
class CaptionHealthDetector(
    private val nowMs: () -> Long,
    private val onSpeechNoText: (LegAudioHealthAlarm) -> Unit,
    private val sustainMs: Long = SUSTAIN_MS,
    private val openDbfs: Double = OPEN_DBFS,
    private val closeDbfs: Double = CLOSE_DBFS,
) {

    private class LegState {
        var speechActive: Boolean = false
        var runStartMs: Long = -1L
        var samplesSinceText: Long = 0L
        var peakDbfs: Double = Double.NEGATIVE_INFINITY
        var lastTextAtMs: Long = Long.MIN_VALUE
        var alarmed: Boolean = false
        var droppedMs: Long = 0L
        var gapCount: Int = 0
    }

    private val lock = Any()
    private val legs: Map<PcmTapDirection, LegState> =
        PcmTapDirection.entries.associateWith { LegState() }

    /** Sustain converted to 16 kHz samples (chunks at the drain are always 16 kHz). */
    private val sustainSamples: Long = sustainMs * SAMPLE_RATE_HZ / 1000L

    /**
     * One drained chunk for [direction]. [atMs] is the capture timestamp of
     * the chunk (same clock for both legs' text events, i.e. [nowMs]).
     */
    fun onAudio(direction: PcmTapDirection, samples: ShortArray, atMs: Long) {
        onAudio(direction, samples, 0, samples.size, atMs)
    }

    /** Ranged form for a partially written PULL buffer (no copy per write). */
    fun onAudio(direction: PcmTapDirection, samples: ShortArray, offset: Int, count: Int, atMs: Long) {
        val dbfs = AudioLevel.rmsDbfs(samples, offset, count)
        val alarm: LegAudioHealthAlarm? = synchronized(lock) {
            val leg = legs.getValue(direction)
            when {
                dbfs >= openDbfs -> {
                    if (!leg.speechActive) {
                        leg.speechActive = true
                        leg.runStartMs = atMs
                        leg.samplesSinceText = 0L
                        leg.peakDbfs = dbfs
                        leg.droppedMs = 0L
                        leg.gapCount = 0
                    } else if (dbfs > leg.peakDbfs) {
                        leg.peakDbfs = dbfs
                    }
                    leg.samplesSinceText += count
                    if (!leg.alarmed && leg.samplesSinceText >= sustainSamples) {
                        leg.alarmed = true
                        LegAudioHealthAlarm(
                            direction = direction,
                            // The no-text stretch starts at the later of the
                            // run start and the last text for this leg.
                            windowStartMs = maxOf(leg.runStartMs, leg.lastTextAtMs),
                            windowEndMs = maxOf(leg.runStartMs, atMs),
                            rmsDbfs = leg.peakDbfs.toFloat(),
                            droppedMs = leg.droppedMs,
                            gapCount = leg.gapCount,
                        )
                    } else {
                        null
                    }
                }

                dbfs <= closeDbfs -> {
                    leg.speechActive = false
                    null
                }

                // Hysteresis band: keep the run state, only track a louder peak.
                else -> {
                    if (leg.speechActive) {
                        leg.samplesSinceText += count
                        if (dbfs > leg.peakDbfs) leg.peakDbfs = dbfs
                    }
                    null
                }
            }
        }
        if (alarm != null) {
            // The drain thread must never die because an event sink threw:
            // an alarm is advisory, the audio path is not.
            runCatching { onSpeechNoText(alarm) }
        }
    }

    /**
     * Text (partial or final) for [direction]: re-arms the alarm episode and
     * restarts the sustain baseline - the next alarm needs another full window
     * of speech with no text, so one early partial can never immunise a wedged
     * engine for the rest of the call.
     */
    fun onText(direction: PcmTapDirection) {
        synchronized(lock) {
            val leg = legs.getValue(direction)
            leg.lastTextAtMs = nowMs()
            leg.alarmed = false
            leg.samplesSinceText = 0L
        }
    }

    /** Audio loss for [direction]: attributed to the current speech run, if any. */
    fun onGap(direction: PcmTapDirection, droppedMs: Long) {
        synchronized(lock) {
            val leg = legs.getValue(direction)
            if (!leg.speechActive) return
            leg.gapCount++
            if (droppedMs > 0L) leg.droppedMs += droppedMs
        }
    }

    /** Call/session boundary or captions off: forget every run and alarm. */
    fun reset() {
        synchronized(lock) {
            for (leg in legs.values) {
                leg.speechActive = false
                leg.runStartMs = -1L
                leg.samplesSinceText = 0L
                leg.peakDbfs = Double.NEGATIVE_INFINITY
                leg.lastTextAtMs = Long.MIN_VALUE
                leg.alarmed = false
                leg.droppedMs = 0L
                leg.gapCount = 0
            }
        }
    }

    companion object {
        /** Drain chunks are always resampled to 16 kHz. */
        const val SAMPLE_RATE_HZ: Int = 16_000

        /** Speech is present at or above this level. ASSUMPTION (calibrate). */
        const val OPEN_DBFS: Double = -45.0

        /** Speech ends at or below this level (hysteresis band in between). ASSUMPTION. */
        const val CLOSE_DBFS: Double = -50.0

        /** Sustained speech without text before the alarm. ASSUMPTION (calibrate). */
        const val SUSTAIN_MS: Long = 3_000L
    }
}
