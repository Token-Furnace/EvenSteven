package org.evensteven.phone.service

import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * NPU-transcript spike: whisper.cpp transcriber stub - universal CPU floor.
 *
 * Design intent: whisper.cpp is the universal CPU floor of the chain - it must
 * work on emulators and devices without NPU delegates, so it is the last
 * backend the engine falls back to. When bundled it runs native whisper.cpp
 * through the JNI bridge; this spike slice does not bundle the native runtime
 * yet (native .so integration is a parallel seat proof - whisper.cpp sources
 * are not vendored here).
 *
 * Spike slice: availability is false with the honest reason "native runtime not
 * bundled yet" - never fake success, never TODO stubs that throw.
 */
class WhisperCppTranscriber : Transcriber {

    override val id: TranscriptionBackendId = TranscriptionBackendId.WHISPER_CPP

    override fun isAvailable(): BackendAvailability =
        BackendAvailability(backend = id, available = false, reason = "native runtime not bundled yet")

    override fun start() {
        // Unreachable while unavailable: the engine never starts a backend it
        // did not select as first available.
    }

    override fun stop() {
        // No-op until started; engine stop is idempotent.
    }

    override fun pushPcm(direction: PcmTapDirection, frames: ShortArray, sampleRateHz: Int) {
        // No-op until the native runtime is bundled and this backend is active.
    }
}
