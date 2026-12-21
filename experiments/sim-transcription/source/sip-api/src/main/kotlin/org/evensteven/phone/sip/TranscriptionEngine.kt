package org.evensteven.phone.sip

/**
 * NPU-transcript spike: transcription backend fallback chain.
 *
 * Selection order is fixed [TranscriptionBackendId.LITERT] ->
 * [TranscriptionBackendId.ORT_QNN] -> [TranscriptionBackendId.WHISPER_CPP]
 * regardless of [backends] list order; the first backend whose
 * [Transcriber.isAvailable] verdict is available wins and receives [start].
 * Every backend skipped for unavailability is reported through
 * [TranscriptionListener.onUnavailable] with its typed reason before the next
 * candidate is tried; when none is available the listener receives
 * [UnavailableReason.AllBackends] and the engine stays inert.
 *
 * The engine never throws: backend or listener failures are contained (a
 * crashing backend counts as unavailable and the chain continues). Starting is
 * the caller's gated decision (toggle on); this class assumes the caller
 * enables transcription before calling [start].
 */
class TranscriptionEngine(
    private val backends: List<Transcriber>,
    private val listener: TranscriptionListener,
) {

    private var active: Transcriber? = null
    private var droppedBeforeStart = 0

    /** Pick the first available backend in LITERT -> ORT_QNN -> WHISPER_CPP order. */
    fun start() {
        if (active != null) return // already started: idempotent
        val ordered = backends.sortedBy { priorityOf(it.id) }
        for (candidate in ordered) {
            val verdict = safeAvailability(candidate)
            if (!verdict.available) {
                reportBackendUnavailable(candidate.id, verdict.reason)
                continue
            }
            val startError = runCatching { candidate.start(); null as Throwable? }.getOrElse { it }
            if (startError != null) {
                reportBackendUnavailable(
                    candidate.id,
                    "start crashed category=" + startError.javaClass.simpleName
                )
                continue
            }
            active = candidate
            return
        }
        safe { listener.onUnavailable(UnavailableReason.AllBackends) }
    }

    /** Stop the active backend; safe and idempotent when nothing is active. */
    fun stop() {
        val current = active ?: return
        active = null
        safe { current.stop() }
    }

    /**
     * Forward one PCM chunk to the active backend. Frames pushed before [start]
     * (or after every backend proved unavailable) are dropped silently; the
     * drop counter is bookkeeping only, nothing is logged per frame.
     */
    fun pushPcm(direction: PcmTapDirection, frames: ShortArray, sampleRateHz: Int) {
        val current = active ?: run {
            droppedBeforeStart++
            return
        }
        safe { current.pushPcm(direction, frames, sampleRateHz) }
    }

    /** Bookkeeping counter of chunks dropped before a backend started. */
    fun droppedBeforeStartCount(): Int = droppedBeforeStart

    private fun safeAvailability(candidate: Transcriber): BackendAvailability =
        runCatching { candidate.isAvailable() }.getOrElse { err ->
            BackendAvailability(candidate.id, false, "availability crashed category=" + err.javaClass.simpleName)
        }

    private fun reportBackendUnavailable(backend: TranscriptionBackendId, reason: String?) {
        val loudReason = reason?.takeIf { it.isNotBlank() }
            ?: "unavailable without reason category=contract-violation backend=" + backend
        safe { listener.onUnavailable(UnavailableReason.Backend(backend, loudReason)) }
    }

    private fun safe(block: () -> Unit) {
        runCatching { block() }
    }

    private fun priorityOf(id: TranscriptionBackendId): Int = when (id) {
        TranscriptionBackendId.LITERT -> 0
        TranscriptionBackendId.ORT_QNN -> 1
        TranscriptionBackendId.WHISPER_CPP -> 2
    }
}
