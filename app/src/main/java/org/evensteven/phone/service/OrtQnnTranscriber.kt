package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * NPU-transcript spike: ONNX Runtime QNN transcriber stub - Phase-3 comparator.
 *
 * Design intent: Phase 3 compares ORT-QNN transcript quality against the
 * primary NPU path; it is not the production default. Like every backend here
 * it must report honest availability with its reason - an unavailable verdict
 * is typed and never silent, so the fallback chain skips it with the reason
 * surfaced through [org.evensteven.phone.sip.TranscriptionListener].
 *
 * Spike slice: the ORT-QNN delegate is not bundled in this build, so
 * availability is false with the honest reason - never fake success.
 */
class OrtQnnTranscriber : Transcriber {

    override val id: TranscriptionBackendId = TranscriptionBackendId.ORT_QNN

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
