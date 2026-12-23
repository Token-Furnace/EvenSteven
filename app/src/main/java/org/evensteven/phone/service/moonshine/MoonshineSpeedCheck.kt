package org.evensteven.phone.service.moonshine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.sip.LegRtfSnapshot
import org.evensteven.phone.sip.PcmTapDirection

/**
 * Decodes the same speech on two streams at the same time, on two threads as in
 * a call, and compares the time it took with the length of the audio (#834).
 *
 * FAST needs both sides below [MoonshineConfig.rtfClear], the limit a paused
 * leg must reach to go on: a phone between that and real time would stop now
 * and then. Audio is fed without waiting, so each side is measured while the
 * other one uses the processor all the time.
 *
 * The speech must produce text on both sides. Otherwise the engine skipped the
 * real work (as it does for silence or a tone) and the time proves nothing.
 *
 * [directions] defaults to both call sides; a one-side run (the Nemotron
 * check's fallback probe) passes a single direction and gets the same
 * verdict for that side alone. [lastSnapshots] exposes the per-side RTF of
 * the last run so a caller can judge the combined load of both sides, which
 * the per-side [verdict] alone cannot express.
 */
class MoonshineSpeedCheck(
    private val speech: ShortArray,
    private val decoders: (PcmTapDirection) -> MoonshineDecoder,
    private val config: MoonshineConfig = MoonshineConfig(),
    private val nowMs: () -> Long,
    /** Android slows a hot phone down, so nothing measured then counts. */
    private val tooHot: () -> Boolean = { false },
    /** On the thread of a side after its last engine call, also when nobody waits any more. */
    private val onSideDone: () -> Unit = {},
    private val directions: List<PcmTapDirection> = PcmTapDirection.entries,
) {

    private class Side(val rtf: LegRtfSnapshot?, val heardText: Boolean, val tooSlow: Boolean)

    /** Per-side RTF snapshots of the last [run], in [directions] order; null where a side produced none. */
    @Volatile
    var lastSnapshots: List<LegRtfSnapshot?> = emptyList()
        private set

    /**
     * UNKNOWN when cancelled, interrupted, failed, too hot, or not finished
     * within [timeoutMs]. Returns at once then; each side ends by itself after
     * the engine call it is in, and tells [onSideDone].
     */
    fun run(timeoutMs: Long, cancelled: () -> Boolean): CaptionSpeed {
        lastSnapshots = emptyList()
        if (tooHot() || cancelled()) {
            directions.forEach { _ -> onSideDone() }
            return CaptionSpeed.UNKNOWN
        }
        val stop = AtomicBoolean(false)
        val opened = CountDownLatch(directions.size)
        val done = CountDownLatch(directions.size)
        val sides = arrayOfNulls<Side>(directions.size)
        for ((index, direction) in directions.withIndex()) {
            Thread({
                try {
                    sides[index] = runCatching { measure(decoders(direction), opened, stop) }.getOrNull()
                    // One failed or too slow side decides it; the other need not finish.
                    if (sides[index]?.tooSlow != false) stop.set(true)
                } finally {
                    runCatching(onSideDone)
                    opened.countDown()
                    done.countDown()
                }
            }, "caption-speed-${direction.name}").apply { isDaemon = true }.start()
        }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while (!done.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                if (cancelled() || System.nanoTime() >= deadlineNs) return CaptionSpeed.UNKNOWN
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return CaptionSpeed.UNKNOWN
        } finally {
            stop.set(true) // whatever ends the wait, no side goes on without it
        }
        lastSnapshots = sides.map { it?.rtf }
        if (cancelled() || tooHot()) return CaptionSpeed.UNKNOWN
        return verdict(sides.toList())
    }

    private fun verdict(sides: List<Side?>): CaptionSpeed {
        if (sides.any { it?.tooSlow == true }) return CaptionSpeed.SLOW
        val rtfs = sides.map { side ->
            side?.takeIf { it.heardText }?.rtf?.takeIf { it.audioSec >= MIN_AUDIO_SEC } ?: return CaptionSpeed.UNKNOWN
        }
        return if (rtfs.all { it.rtf < config.rtfClear }) CaptionSpeed.FAST else CaptionSpeed.SLOW
    }

    /** Null when the engine failed or [stop] was set. */
    private fun measure(decoder: MoonshineDecoder, opened: CountDownLatch, stop: AtomicBoolean): Side? {
        var failed = false
        var heardText = false
        decoder.setEventListener { event ->
            when (event) {
                is MoonshineEvent.Error -> failed = true
                is MoonshineEvent.LineStarted -> if (event.text.isNotBlank()) heardText = true
                is MoonshineEvent.LineTextChanged -> if (event.text.isNotBlank()) heardText = true
                is MoonshineEvent.LineCompleted -> if (event.text.isNotBlank()) heardText = true
            }
        }
        val handle = decoder.createStream()
        try {
            decoder.startStream(handle)
            opened.countDown()
            while (!opened.await(POLL_MS, TimeUnit.MILLISECONDS)) if (stop.get()) return null
            val measured = RtfAccumulator()
            val totalSec = speech.size.toDouble() / config.sampleRateHz
            var pendingSec = 0.0
            var wallSec = 0.0
            var warm = false
            for (from in speech.indices step config.chunkSamples) {
                if (stop.get() || failed) return null
                val pcm = speech.copyOfRange(from, minOf(from + config.chunkSamples, speech.size))
                pendingSec += pcm.size.toDouble() / config.sampleRateHz
                val t0 = nowMs()
                decoder.addAudio(handle, pcm, config.sampleRateHz)
                val wallMs = nowMs() - t0
                if (wallMs < config.analysisMinWallMs) continue
                // The first pass on a fresh stream is always slow and says nothing.
                if (warm) {
                    measured.onPass(pendingSec, wallMs / 1000.0)
                    wallSec += wallMs / 1000.0
                }
                warm = true
                pendingSec = 0.0
                // Already longer than all of the audio: no need to hear the rest.
                if (!failed && wallSec > totalSec * config.rtfTrigger) return Side(measured.snapshot(), heardText, tooSlow = true)
            }
            return if (failed) null else Side(measured.snapshot(), heardText, tooSlow = false)
        } finally {
            // Not stopped first: that decodes the rest once more, for a text nobody
            // needs, while a call may be waiting for the processor.
            runCatching { decoder.freeStream(handle) }
        }
    }

    private companion object {
        const val POLL_MS = 10L

        /** Less measured audio than this is no evidence. */
        const val MIN_AUDIO_SEC = 1.0
    }
}
