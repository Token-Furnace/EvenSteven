package org.evensteven.phone.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.service.nemotron.NemotronDecoder
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.nemotron.TwoSideLoop
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriberCapability
import org.evensteven.phone.sip.TranscriptionBackendId

/**
 * Lab engine (#834): Nemotron Streaming EN 0.6B int8 on the CPU for both call
 * sides, one loaded model with one stream per side. Queue, silence gate,
 * keep-up pause, gaps and load measurement are Moonshine's
 * [MoonshineBackendCore]. Audio stays in memory; the log carries only numbers.
 */
class NemotronTranscriber(context: Context, sink: CaptionSink) : Transcriber {

    override val id = TranscriptionBackendId.NEMOTRON
    override val capabilities = setOf(TranscriberCapability.PUSH)

    private val files = NemotronModelFiles(context.applicationContext.filesDir)
    private val engine = NemotronEngine(files) { Log.i(TAG, it) }
    private val config = NemotronTuning.config()
    private val core = MoonshineBackendCore(
        sink = sink,
        decoderFactory = { NemotronDecoder(engine::loadSettled, engine::openStream) },
        config = config,
        nowMs = SystemClock::elapsedRealtime,
    )
    private val loop = TwoSideLoop(
        core,
        idle = { SystemClock.sleep(config.pollMs) },
        onRound = ::logLoadSometimes,
    )
    private val started = AtomicBoolean(false)
    private var thread: Thread? = null
    private var lastLogAtMs = 0L

    override fun isAvailable(): BackendAvailability = when {
        !NemotronEngine.libraryLoads() ->
            BackendAvailability(id, false, "sherpa-onnx library not loadable on this ABI")
        !files.present() ->
            BackendAvailability(id, false, "model files missing or incomplete in files/models/${NemotronModelFiles.DIR_NAME}")
        else -> BackendAvailability(id, true, null)
    }

    override fun peekAvailability(): BackendAvailability = isAvailable()

    override val availabilityPeekSupported: Boolean get() = true

    /** Loads the model while the call rings; runs on a background thread. */
    override fun prepare(): BackendAvailability {
        val verdict = isAvailable()
        if (!verdict.available) return verdict
        engine.startLoad()
        return if (engine.awaitLoaded()) verdict else BackendAvailability(id, false, "model load failed")
    }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        engine.startLoad()
        engine.decodingStarted()
        core.start()
        lastLogAtMs = SystemClock.elapsedRealtime()
        thread = Thread({
            try {
                loop.run()
            } finally {
                logLoad("end")
                engine.decodingEnded()
            }
        }, "nemotron-decode").apply { isDaemon = true; start() }
    }

    override fun pushPcm(chunk: PcmChunk) = core.pushPcm(chunk)

    override fun setDecoding(direction: PcmTapDirection, on: Boolean) =
        core.setDecoding(direction, on)

    /** Bounded: a pass that hangs never holds up the end of the call. */
    override fun stop() {
        core.requestStop()
        engine.requestClose()
        val running = thread ?: return
        thread = null
        runCatching { running.join(config.stopDrainBoundMs + STOP_JOIN_SLACK_MS) }
        if (running.isAlive) loop.unfinished().forEach { core.leg(it).markAbandoned() }
    }

    override fun rtfSnapshot(): RtfSnapshot? =
        core.rtfSnapshot().takeIf { it.near != null || it.far != null }

    private fun logLoadSometimes() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogAtMs < LOG_INTERVAL_MS) return
        lastLogAtMs = now
        logLoad("call-to-date")
    }

    /** Same text as the transcript's RTF line: processing seconds per second of audio, per side. */
    private fun logLoad(label: String) {
        formatRtfSummary(rtfSnapshot())?.let { Log.i(TAG, "rtf $label $it") }
    }

    private companion object {
        const val TAG = "NemotronBackend"
        const val STOP_JOIN_SLACK_MS = 4_000L
        const val LOG_INTERVAL_MS = 30_000L
    }
}
