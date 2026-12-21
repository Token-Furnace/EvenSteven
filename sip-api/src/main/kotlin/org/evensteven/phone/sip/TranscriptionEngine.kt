package org.evensteven.phone.sip

/**
 * Transcription backend selection and single-active-backend binding (#834).
 *
 * Selection is EXPLICIT when [requested] is set (the settings choice): only
 * that backend is considered and its unavailability is reported, never worked
 * around. With [requested] == null the legacy spike fallback order applies
 * ([TranscriptionBackendId.LITERT] -> [TranscriptionBackendId.ORT_QNN] ->
 * [TranscriptionBackendId.WHISPER_CPP] -> product engines); that chain is not
 * v1 product behavior, it only keeps the spike stubs working.
 *
 * The first available candidate receives [Transcriber.start]. Every backend
 * skipped for unavailability is reported through [TranscriptionListener.onUnavailable]
 * with its typed reason before the next candidate is tried; when none is
 * available the listener receives [UnavailableReason.AllBackends] and the
 * engine stays inert.
 *
 * The engine never throws: backend or listener failures are contained (a
 * crashing backend counts as unavailable and the chain continues). Starting is
 * the caller's gated decision (captions enabled); this class assumes the caller
 * enables transcription before calling [start].
 */
class TranscriptionEngine(
    private val backends: List<Transcriber>,
    private val listener: TranscriptionListener,
    /**
     * Explicit backend requested by the settings choice; null keeps the
     * legacy spike fallback order. A requested backend that is not in
     * [backends] is reported unavailable, never silently replaced.
     */
    private val requested: TranscriptionBackendId? = null,
) {

    private var active: Transcriber? = null
    private var droppedBeforeStart = 0

    /**
     * Backends that ran [Transcriber.prepare] (they may hold real resources,
     * e.g. a loaded model) but were never started. [stop] releases them too,
     * so a call that ends between ringing and connect does not leak.
     * Concurrent: prepare runs on a background dispatcher, stop on the call
     * thread.
     */
    private val prepared: MutableSet<Transcriber> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The bound backend, if any. */
    fun activeBackend(): Transcriber? = active

    /** Start the requested backend, or the first available in fallback order. */
    fun start() {
        if (active != null) return // already started: idempotent
        val ordered = if (requested != null) {
            backends.filter { it.id == requested }.sortedBy { priorityOf(it.id) }
        } else {
            backends.sortedBy { priorityOf(it.id) }
        }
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
            prepared.remove(candidate)
            return
        }
        safe { listener.onUnavailable(UnavailableReason.AllBackends) }
    }

    /**
     * Readiness pass over the candidate backends (model files, native load)
     * without binding or delivering audio. Used by the coordinator at call
     * ringing: the Moonshine model takes seconds to load, far too long to pay
     * mid-speech. Never throws; each verdict is returned in candidate order.
     */
    fun prepare(): List<BackendAvailability> =
        backends.map { candidate ->
            val verdict = runCatching { candidate.prepare() }.getOrElse { err ->
                BackendAvailability(
                    candidate.id,
                    false,
                    "prepare crashed category=" + err.javaClass.simpleName,
                )
            }
            prepared.add(candidate)
            verdict
        }

    /** Stop the active backend; safe and idempotent when nothing is active. */
    fun stop() {
        val current = active
        active = null
        if (current != null) safe { current.stop() }
        // Release backends that were prepared but never started (idempotent
        // stop is part of the Transcriber contract).
        for (candidate in prepared) safe { candidate.stop() }
        prepared.clear()
    }

    /**
     * Forward one drained 16 kHz chunk to the active backend. Chunks pushed
     * before [start] (or after every backend proved unavailable) are dropped
     * silently; the drop counter is bookkeeping only, nothing is logged per
     * chunk.
     */
    fun pushPcm(chunk: PcmChunk) {
        val current = active ?: run {
            droppedBeforeStart++
            return
        }
        safe { current.pushPcm(chunk) }
    }

    /**
     * Pull-mode writer for one leg of the active backend, or null when the
     * active backend is push-style (or nothing is active).
     */
    fun legWriter(callKey: String, direction: PcmTapDirection): LegPcmWriter? {
        val current = active as? PullTranscriber ?: return null
        return runCatching { current.legWriter(callKey, direction) }.getOrNull()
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
        TranscriptionBackendId.MLKIT_ADVANCED -> 3
        TranscriptionBackendId.MOONSHINE -> 4
        TranscriptionBackendId.MLKIT_BASIC -> 5
    }
}
