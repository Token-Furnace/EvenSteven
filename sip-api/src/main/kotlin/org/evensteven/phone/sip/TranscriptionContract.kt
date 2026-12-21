package org.evensteven.phone.sip

/**
 * Engine-neutral transcription contract above the PCM tap ([PcmTapSink])
 * (#834).
 *
 * Engine selection is EXPLICIT: the settings choice decides which backend is
 * requested; [TranscriptionEngine] binds at most one active backend at a time.
 * The legacy spike chain (LITERT -> ORT_QNN -> WHISPER_CPP) remains only as the
 * fallback order for the spike stub backends and is not v1 product behavior.
 *
 * Backends stay honest: an unavailable backend says so with a typed reason and
 * is skipped - never silently replaced inside itself.
 */
enum class TranscriptionBackendId {
    // Spike stub backends (placeholders; real product engines below).
    LITERT,
    ORT_QNN,
    WHISPER_CPP,

    // Product engines (#834).
    MOONSHINE,
    MLKIT_BASIC,
    MLKIT_ADVANCED,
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

/** How a backend consumes audio: pushed chunks or a pulled per-leg stream. */
enum class TranscriberCapability {
    /** Coordinator drains the ring into [Transcriber.pushPcm]. */
    PUSH,

    /** Backend attaches a [LegPcmWriter] and the coordinator drains into it. */
    PULL,
}

/**
 * Optional backend capability (#834, DESIGN-C 3.1 / DESIGN-D): reports the
 * opaque evidence string of the mode that really ran (for example
 * `checkStatus=AVAILABLE`). It is RECORDED in the transcript metadata, never
 * parsed into a UI claim: no API here can prove Basic vs Advanced, so the
 * stored evidence is the only honest witness. Implementations return null
 * when they have nothing to record.
 */
interface ActualModeEvidenceProvider {
    fun actualModeEvidence(): String?
}

/**
 * A transcription backend bound to one backend id. Implementations must be
 * honest: [isAvailable] reflects what this build actually bundles, never fake
 * success. A backend claiming NPU must fail loudly (unavailable) rather than
 * silently falling back to CPU inside itself - the engine, not the backend,
 * owns backend-to-backend fallback.
 */
interface Transcriber {
    val id: TranscriptionBackendId

    /** Delivery styles this backend supports; the coordinator picks by this. */
    val capabilities: Set<TranscriberCapability> get() = setOf(TranscriberCapability.PUSH)

    /** Verdict including the honest reason when unavailable. Never throws. */
    fun isAvailable(): BackendAvailability

    /**
     * Optional provisioning/check step (model files present, library loads);
     * defaults to [isAvailable]. Never throws; a failure is an unavailable
     * verdict with its reason.
     */
    fun prepare(): BackendAvailability = isAvailable()

    /** Start the backend after [TranscriptionEngine] selected it as active. */
    fun start()

    /** Stop the backend; safe even if [start] never ran. */
    fun stop()

    /**
     * One drained chunk of 16 kHz PCM16 for the active call (#834). The chunk
     * carries its direction, call generation and sequence keys; ownership
     * stays with the caller, copy what you keep. Runs on the drain thread,
     * never the audio thread.
     */
    fun pushPcm(chunk: PcmChunk)
}

/**
 * Pull-style backend (e.g. ML Kit reading an [LegPcmWriter] pipe end). The
 * backend supplies the writer for a leg; the coordinator drain thread pumps
 * the resampled ring into it and respects backpressure there only.
 */
interface PullTranscriber : Transcriber {
    override val capabilities: Set<TranscriberCapability> get() = setOf(TranscriberCapability.PULL)

    /**
     * Writer for one leg of [callKey], or null when the backend cannot serve
     * that leg (no pipe, session limit, ...). Called on the drain/setup
     * thread, never the audio thread.
     */
    fun legWriter(callKey: String, direction: PcmTapDirection): LegPcmWriter?

    /** Pull backends consume audio through [legWriter], not pushed chunks. */
    override fun pushPcm(chunk: PcmChunk) {}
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

    /**
     * The backend detected a discontinuity (decoder reset, keep-up pause,
     * dropped audio). [category] is a short category token, never transcript
     * text; the UI renders a `[gap]` marker.
     */
    fun onGap(backend: TranscriptionBackendId, direction: PcmTapDirection, category: String) {}
}
