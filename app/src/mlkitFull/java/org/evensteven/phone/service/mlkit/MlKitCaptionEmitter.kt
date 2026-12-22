package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Maps one ML Kit leg's neutral events to the foundation caption contracts
 * (#834): recognized segments go to [CaptionSink] with engine-owned utterance
 * ids, runtime unavailability goes to [TranscriptionListener].
 *
 * The call generation is read at emit time from the pipeline, so events of a
 * superseded call epoch are dropped by the store, not emitted with a stale key.
 * Caption timestamps are monotonic (`nowMs`), keeping the store's
 * per-direction ordering check happy.
 */
class MlKitCaptionEmitter(
    private val sink: CaptionSink,
    private val listener: TranscriptionListener,
    private val backendId: TranscriptionBackendId,
    private val direction: PcmTapDirection,
    private val generation: () -> Long,
    private val nowMs: () -> Long,
    /**
     * Shared per-leg utterance counter: a gap reopens a NEW stream for the same
     * direction, and the store maps engine utterance ids per direction - ids
     * must never repeat across streams or a new utterance would be dropped as
     * already-finalised.
     */
    private val utteranceCounter: AtomicLong = AtomicLong(0L),
) {
    private val revision = AtomicInteger(0)
    private val unavailableReported = AtomicBoolean(false)

    fun partial(text: String) {
        if (text.isBlank()) return
        sink.onPartial(key(), text)
        revision.incrementAndGet()
    }

    fun final(text: String) {
        if (text.isNotBlank()) sink.onFinal(key(), text)
        utteranceCounter.incrementAndGet()
        revision.set(0)
    }

    fun gap(category: String) {
        sink.onGap(key(), category)
    }

    /** AudioLevel has no contract surface yet; kept as a no-op for telemetry later. */
    fun audioLevel(level: Int) {
        // Intentionally no-op: never log transcript-adjacent data per frame.
    }

    /** One typed runtime-unavailable event per stream; the reason is verbatim category text. */
    fun unavailable(reason: String) {
        if (unavailableReported.compareAndSet(false, true)) {
            listener.onUnavailable(UnavailableReason.Backend(backendId, reason))
        }
    }

    private fun key(): CaptionKey = CaptionKey(
        callGeneration = generation(),
        direction = direction,
        engineUtteranceId = utteranceCounter.get(),
        revision = revision.get(),
        capturedAtMs = nowMs(),
    )
}
