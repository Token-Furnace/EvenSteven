package org.evensteven.phone.service

import org.evensteven.phone.sip.PcmChunk

/**
 * When the user spoke, from the first to the last loud chunk (#834).
 *
 * Muted and held audio never gets here, and such a break starts a new span, so
 * a mark made from a span does not claim words where nobody was recorded.
 */
internal class NearSpeechSpans {
    private val spans = ArrayList<LongRange>()
    private var lastEndMs = 0L
    private var open = false

    @Synchronized
    fun add(chunk: PcmChunk) {
        val endMs = chunk.capturedAtMs + chunk.sampleCount * 1000L / RATE_HZ
        if (chunk.capturedAtMs - lastEndMs > BREAK_MS) open = false
        lastEndMs = endMs
        if (AudioLevel.rmsDbfs(chunk.samples) < CaptionHealthDetector.OPEN_DBFS) return
        if (open) spans += spans.removeAt(spans.lastIndex).first..endMs
        else spans += chunk.capturedAtMs..endMs
        open = true
    }

    /** Spans from before those added from now on. */
    @Synchronized
    fun addAll(other: List<LongRange>) {
        spans += other
        spans.sortBy { it.first }
        open = false
    }

    /** All spans so far; they are forgotten here. */
    @Synchronized
    fun take(): List<LongRange> = spans.toList().also {
        spans.clear()
        open = false
    }

    private companion object {
        const val BREAK_MS = 1_000L

        /** The ring resamples everything to this. */
        const val RATE_HZ = 16_000
    }
}
