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

    // NPU engine (#834), the only one the app binds. The other names stay
    // because saved transcripts store them.
    NEMOTRON,
}

/**
 * Availability verdict for one backend. [available] == false must always carry
 * a [reason] (unavailable reasons are typed values, never silent); a backend
 * that reports unavailable without a reason violates the contract and the
 * engine records it loudly before skipping.
 *
 * [pending] marks a backend whose ASYNCHRONOUS availability probe (for example
 * ML Kit's suspending `checkStatus`) has not answered yet. A pending backend is
 * NOT available: the engine defers it instead of binding it optimistically and
 * retries when the probe reports back. Pending is only meaningful with
 * [available] == false.
 */
data class BackendAvailability(
    val backend: TranscriptionBackendId,
    val available: Boolean,
    val reason: String?,
    val pending: Boolean = false,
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
 * Per-leg real-time factor measurement (#834, DESIGN-B 6.2/6.3): processing
 * wall seconds per audio second over the call's analysis passes. This is the
 * keep-up convention (> 1 = the decoder is slower than real time); DESIGN-B's
 * "audio / wall" formula text is the same ratio inverted, and only this
 * direction makes its 0.7/1.0 thresholds meaningful.
 *
 * [rtf] is the call aggregate sum(wall)/sum(audio); [p50]/[p95] are the
 * backend's percentile estimates of the per-pass RTF distribution (a backend
 * documents its bound); [max] is the exact worst pass. A backend that cannot
 * measure RTF reports no snapshot at all - never zeros or estimates.
 */
data class LegRtfSnapshot(
    val passes: Long,
    val audioSec: Double,
    val wallSec: Double,
    val rtf: Double,
    val p50: Double,
    val p95: Double,
    val max: Double,
)

/**
 * Both legs of one call (#834). A leg is null when nothing was measured for
 * it (for example no analysis pass ran); [combined] is DESIGN-B 6.3's
 * headroom metric near + far, available only when both legs measured at
 * least one pass.
 */
data class RtfSnapshot(
    val near: LegRtfSnapshot? = null,
    val far: LegRtfSnapshot? = null,
) {
    val combined: Double?
        get() = if (near != null && far != null && near.passes > 0 && far.passes > 0) {
            near.rtf + far.rtf
        } else {
            null
        }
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
     * Non-blocking CACHED availability, or null when this backend has no
     * cached fact yet (#834). The engine's retry path must never run a
     * blocking probe on a drain thread, so a backend whose probe is
     * asynchronous (ML Kit `checkStatus`) exposes its cached verdict here and
     * returns null while the probe is in flight. The default null means "no
     * cheap cached fact" - the engine then only uses [isAvailable] at start.
     */
    fun peekAvailability(): BackendAvailability? = null

    /**
     * True when [peekAvailability] is a real cached check for this backend
     * (#834): the engine may then refuse to bind while the cache is empty
     * instead of trusting a possibly in-flight [isAvailable]. Default false
     * keeps synchronous backends on the [isAvailable] path.
     */
    val availabilityPeekSupported: Boolean get() = false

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

    /**
     * Once after [start]: all audio kept from before it has been pushed, what
     * follows is live. A backlog must not be judged as a slow phone (#834).
     */
    fun startupAudioDelivered() {}

    /**
     * Stops ([on] false) or starts decoding one side in the middle of a call.
     * While off the backend spends no model time on it and reports neither
     * text nor gaps for it. Own-side audio from before the switch that will
     * never be decoded is one gap. Any thread; may come before [start].
     */
    fun setDecoding(direction: PcmTapDirection, on: Boolean) {}

    /**
     * Optional RTF telemetry (#834): the call-to-date measurement at the
     * moment of the read. Default null = this backend does not measure RTF
     * (ML Kit has no RTF concept; spike stubs report nothing) - honest, never
     * a fabricated number. Implementations must make this a cheap read of
     * already-published state (no decoder work, no blocking) and it must
     * never be called from the audio thread.
     */
    fun rtfSnapshot(): RtfSnapshot? = null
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

    /**
     * An asynchronous availability probe finished (#834): [backend]'s cached
     * verdict changed. The engine uses this as the retry trigger so a
     * deferred AUTO candidate is bound as soon as it is provably available -
     * no polling. Category-only fact, never audio or text.
     */
    fun onBackendAvailabilityChanged(backend: TranscriptionBackendId) {}
}
