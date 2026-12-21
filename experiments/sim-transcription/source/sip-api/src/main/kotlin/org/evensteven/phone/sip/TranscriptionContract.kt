package org.evensteven.phone.sip

/**
 * NPU-transcript spike: engine-neutral transcription contract above the PCM tap
 * ([PcmTapSink]). Callers that enabled the dev toggle drive one
 * [TranscriptionEngine] per active call audio; engines (Linphone, baresip)
 * deliver decoded PCM through [Transcriber.pushPcm], never through this
 * contract's selection logic.
 *
 * Backend selection order is fixed: [TranscriptionBackendId.LITERT] (primary
 * NPU path) -> [TranscriptionBackendId.ORT_QNN] (Phase-3 comparator) ->
 * [TranscriptionBackendId.WHISPER_CPP] (universal CPU floor). An unavailable
 * backend is skipped with its reason surfaced through
 * [TranscriptionListener.onUnavailable] - never silently.
 */
enum class TranscriptionBackendId {
    LITERT,
    ORT_QNN,
    WHISPER_CPP,
}

/**
 * Availability verdict for one backend. [available] == false must always carry
 * a [reason] (unavailable reasons are typed values, never silent); a backend
 * that reports unavailable without a reason violates the contract and the
 * engine records it loudly before skipping.
 */
data class BackendAvailability(
    val backend: TranscriptionBackendId,
    val available: Boolean,
    val reason: String?,
)

/**
 * A transcription backend bound to one backend id. Implementations must be
 * honest: [isAvailable] reflects what this build actually bundles, never fake
 * success. A backend claiming NPU must fail loudly (unavailable) rather than
 * silently falling back to CPU inside itself - the engine, not the backend,
 * owns backend-to-backend fallback.
 */
interface Transcriber {
    val id: TranscriptionBackendId

    /** Verdict including the honest reason when unavailable. Never throws. */
    fun isAvailable(): BackendAvailability

    /** Start the backend after [TranscriptionEngine] selected it as first available. */
    fun start()

    /** Stop the backend; safe even if [start] never ran. */
    fun stop()

    /**
     * One decoded PCM frame chunk for [direction] at [sampleRateHz] (16-bit
     * mono samples; ownership stays with the caller, copy what you keep).
     */
    fun pushPcm(direction: PcmTapDirection, frames: ShortArray, sampleRateHz: Int)
}

/**
 * Typed unavailable reasons. [Backend] carries which backend was skipped and
 * why; [AllBackends] means no backend in the chain was available.
 */
sealed interface UnavailableReason {
    data class Backend(val backend: TranscriptionBackendId, val reason: String) : UnavailableReason
    data object AllBackends : UnavailableReason
}

/** Consumer of transcription output and availability events. */
interface TranscriptionListener {
    fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String)
    fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String)
    fun onUnavailable(reason: UnavailableReason)
}
