package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * NPU-transcript spike: LiteRT transcriber stub - the primary NPU path.
 *
 * Design intent: wherever the LiteRT delegate is bundled this backend is the
 * primary NPU transcription path (QNN on S25 Ultra, Tensor/Exynos/MediaTek
 * dispatch as available per device). It must surface delegate placement
 * (partition/delegate logging) and FAIL LOUDLY to the next backend in the chain
 * instead of silently falling back to CPU inside a backend that claims NPU: an
 * unavailable verdict always carries its reason so [TranscriptionEngine] skips
 * it honestly and the chain continues.
 *
 * Spike slice: the delegate is not bundled in this build, so availability is
 * false with the honest reason - never fake success.
 */
class LiteRtTranscriber : Transcriber {

    override val id: TranscriptionBackendId = TranscriptionBackendId.LITERT

    override fun isAvailable(): BackendAvailability =
        BackendAvailability(backend = id, available = false, reason = "delegate not bundled in spike build")

    override fun start() {
        // Unreachable while unavailable: the engine never starts a backend it
        // did not select as first available.
    }

    override fun stop() {
        // No-op until started; engine stop is idempotent.
    }

    override fun pushPcm(direction: PcmTapDirection, frames: ShortArray, sampleRateHz: Int) {
        // No-op until the delegate is bundled and this backend is active.
    }
}
