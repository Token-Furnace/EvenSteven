package org.evensteven.phone.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.moonshine.MoonshineConfig
import org.evensteven.phone.service.captionmodel.CaptionModelStager
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriberCapability
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * The Moonshine Medium Streaming PUSH backend (#834, DESIGN-B 5-7).
 *
 * One instance per call owns decoder threads for two streams (one per leg)
 * on the process-wide [MoonshineEngineHolder] native Transcriber (#834,
 * Task A), leased on first [prepare]/[start] so a second ringing call
 * shares the loaded model instead of loading its own copy. The model is
 * loaded once by [prepare] (wired to call ringing by the coordinator) or
 * lazily by [start]; decoder threads wait for the load instead of blocking
 * the call thread. [pushPcm] runs on the caption drain thread and only
 * assembles + enqueues; all decoding, gating, keep-up detection,
 * pause/probe and stream resets happen on the decoder threads through
 * [MoonshineBackendCore].
 */
class MoonshineTranscriber(
    context: Context,
    sink: CaptionSink,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val config: MoonshineConfig = MoonshineConfig(),
) : Transcriber {

    override val id: TranscriptionBackendId = TranscriptionBackendId.MOONSHINE
    override val capabilities: Set<TranscriberCapability> =
        setOf(TranscriberCapability.PUSH)

    private val appContext: Context = context.applicationContext
    private val modelFiles = MoonshineModelFiles(appContext)

    /** Leased on first prepare/start, released by [stop]; null until then. */
    @Volatile
    private var lease: MoonshineEngineHolder.Lease? = null

    /**
     * The engine this call leased, remembered after [stop] releases the
     * lease: a hung decoder thread then reads a closed engine (honest
     * not-ready) instead of silently leasing a fresh one nobody releases.
     */
    @Volatile
    private var acquiredEngine: NativeMoonshineEngine? = null

    @Synchronized
    private fun native(): NativeMoonshineEngine {
        acquiredEngine?.let { return it }
        val leased = MoonshineEngineHolder.acquire(modelFiles.modelDir) { message ->
            Log.d(TAG, message)
        }
        lease = leased
        acquiredEngine = leased.engine
        return leased.engine
    }

    private val core = MoonshineBackendCore(
        sink = sink,
        // Provider, not the engine itself: the core builds decoders at
        // construction, but the lease is only taken on prepare/start.
        decoderFactory = { direction -> NativeMoonshineDecoder({ native() }, direction) },
        config = config,
        nowMs = nowMs,
    )
    private val started = AtomicBoolean(false)
    private val preparing = AtomicBoolean(false)
    private val threads = ArrayList<Thread>(2)

    /**
     * Honest availability without loading anything heavy: the native library
     * must actually load on this device/ABI and the model must be either
     * bundled in this APK or already staged in filesDir.
     */
    override fun isAvailable(): BackendAvailability {
        if (!NativeMoonshineEngine.libraryProbe()) {
            return BackendAvailability(id, false, "moonshine native library not loadable on this ABI")
        }
        val modelsPresent = modelFiles.isStaged() || modelFiles.isBundled()
        if (!modelsPresent) {
            // Staging runs in prepare(): report pending (not unavailable) so
            // AUTO defers Moonshine and rebinds when the staging completes.
            if (preparing.get()) {
                return BackendAvailability(id, false, "model staging/load in progress", pending = true)
            }
            return BackendAvailability(id, false, "model files not bundled or provisioned")
        }
        return BackendAvailability(id, true, null)
    }

    /**
     * Cached-style verdict for the engine retry path (#834): Moonshine's
     * availability check is synchronous and cheap (library probe + file
     * presence), so it can be answered on any thread without a blocking
     * network/SDK probe.
     */
    override fun peekAvailability(): BackendAvailability? = isAvailable()

    override val availabilityPeekSupported: Boolean get() = true

    /**
     * Provision (copy bundled models to filesDir, hash-verified) and preload
     * the model. Callable before call audio exists - the coordinator runs it
     * on a background thread at ringing/connecting, never mid-speech.
     * Synchronized: repeated ringing events for one call reuse one staging
     * and one load (the native load itself is also idempotent).
     */
    @Synchronized
    override fun prepare(): BackendAvailability {
        preparing.set(true)
        try {
            val verdict = isAvailable()
            if (!verdict.available && !verdict.pending) return verdict
            when (val staged = stageMoonshineModel(modelFiles)) {
                is CaptionModelStager.Outcome.Failed ->
                    return BackendAvailability(id, false, "model staging failed: ${staged.reason}")
                is CaptionModelStager.Outcome.Ready -> Unit
            }
            val (loaded, reason) = native().loadBlocking()
            return if (loaded) {
                BackendAvailability(id, true, null)
            } else {
                BackendAvailability(id, false, reason ?: "model load failed")
            }
        } finally {
            preparing.set(false)
        }
    }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        // If prepare() never ran (pipeline created at connect, e.g. an
        // outgoing call), the model is not staged yet. Stage first on the
        // load thread - disk I/O, never the caller - then load.
        native().startLoadAfter {
            when (val staged = stageMoonshineModel(modelFiles)) {
                is CaptionModelStager.Outcome.Failed -> staged.reason
                is CaptionModelStager.Outcome.Ready -> null
            }
        }
        core.start()
        for (direction in PcmTapDirection.entries) {
            val thread = Thread({ decoderLoop(direction) }, "moonshine-${direction.name}")
            thread.isDaemon = true
            // Default app priority is already below Android's audio threads
            // (URGENT_AUDIO is -19; apps cannot raise above the audio priority).
            threads.add(thread)
            thread.start()
        }
    }

    private fun decoderLoop(direction: PcmTapDirection) {
        val leased = native()
        leased.decoderStarted()
        try {
            while (core.shouldContinue(direction)) {
                if (!core.step(direction)) {
                    try {
                        Thread.sleep(config.pollMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        } finally {
            runCatching { core.finish(direction) }
            leased.decoderExited()
        }
    }

    /**
     * Stops the legs, lets the bounded tail drain finish, and releases the
     * native instance once both decoder threads are gone. Bounded: a decoder
     * stuck inside a native pass never blocks call teardown.
     */
    override fun stop() {
        if (!started.get()) {
            releaseLease()
            return
        }
        core.requestStop()
        val deadline = nowMs() + config.stopDrainBoundMs + STOP_JOIN_SLACK_MS
        for ((direction, thread) in PcmTapDirection.entries.zip(threads)) {
            val remaining = deadline - nowMs()
            if (remaining > 0L) runCatching { thread.join(remaining) }
            if (thread.isAlive) core.leg(direction).markAbandoned()
        }
        threads.clear()
        // Last lease out closes the shared native transcriber (its decoder
        // threads have left; a hung one delays the free inside it).
        releaseLease()
    }

    private fun releaseLease() {
        lease?.close()
        lease = null
    }

    override fun pushPcm(chunk: PcmChunk) {
        core.pushPcm(chunk)
    }

    override fun setDecoding(direction: PcmTapDirection, on: Boolean) = core.setDecoding(direction, on)

    /**
     * #834 RTF telemetry: the pure-JVM core's call-to-date per-leg measurement
     * (analysis passes only, DESIGN-B 6.2). Cheap atomic reads, never on the
     * audio thread; null while no analysis pass has run - never zeros.
     */
    override fun rtfSnapshot(): RtfSnapshot? {
        val snapshot = core.rtfSnapshot()
        return snapshot.takeIf { it.near != null || it.far != null }
    }

    private companion object {
        const val TAG = "MoonshineBackend"

        /** Extra wait over the tail-drain bound: one native pass (up to 3.7 s measured on a Galaxy S20) may still be running. */
        const val STOP_JOIN_SLACK_MS = 4_000L
    }
}
