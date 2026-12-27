package org.evensteven.phone.service.npu

import android.content.Context
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.service.NpuProtocol
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * The one loaded model of this service (#834): sherpa-onnx with the provider
 * of the selected pack (Qualcomm NPU or CPU), one recognizer, two streams,
 * one worker thread (the bench setup that ran on the SM8750). All native calls happen on the worker thread;
 * the binder handler only enqueues into a bounded queue. The recognizer
 * is kept through a CLOSE so a following call within
 * [IDLE_DESTROY_MS] can reuse it (fresh streams), and is destroyed by
 * the worker once no session has been open for that long.
 */
internal class NpuEngine(context: Context, private val files: NpuModelFiles) {

    private sealed interface Task {
        val sessionId: Int
    }

    private data class Load(override val sessionId: Int, val reply: Messenger?) : Task
    private data class Audio(
        override val sessionId: Int,
        val side: Int,
        val pcm: ByteArray,
        val rateHz: Int,
    ) : Task

    private data class SelfTest(override val sessionId: Int, val reply: Messenger?) : Task
    private data class Transcribe(override val sessionId: Int, val wav: File, val reply: Messenger?) : Task
    private data class Flush(override val sessionId: Int, val side: Int) : Task
    private data class Reset(override val sessionId: Int, val side: Int, val mode: Int) : Task
    private data class Close(
        override val sessionId: Int,
        val final: Boolean = false,
    ) : Task

    private val appContext: Context = context.applicationContext
    private val queue = ArrayBlockingQueue<Task>(QUEUE_CAPACITY)
    private val queueLock = Any()
    private val stopped = AtomicBoolean(false)

    @Volatile private var sessionId = -1
    @Volatile private var reply: Messenger? = null
    @Volatile private var droppedAudio = 0L

    /** A call is waiting: work that is not a call (the self-test) stops between passes. */
    @Volatile private var callWaiting = false

    /** When the last session ended (0 = none pending); idle destroy runs off it. */
    @Volatile private var idleSinceMs = 0L

    private var recognizer: OnlineRecognizer? = null
    private val streams: Array<OnlineStream?> = arrayOfNulls(2)
    private val passes = LongArray(2)
    private val epochs = IntArray(2)
    private val broken = BooleanArray(2)

    private var windowBusyMs = 0.0
    private var windowStartMs = SystemClock.elapsedRealtime()

    private val worker = Thread({ runLoop() }, "npu-engine").apply {
        isDaemon = true
        start()
    }

    /** Loads the model when the worker gets to it, then answers OPENED. */
    fun open(sessionId: Int, reply: Messenger?) {
        callWaiting = true
        this.sessionId = sessionId
        this.reply = reply
        // A following session inside the idle window cancels the destroy;
        // the worker is serial, so the check in the loop cannot race this.
        idleSinceMs = 0L
        offerControl(Load(sessionId, reply))
    }

    /** CPU route (#834): measures, on the worker, whether this phone keeps up. */
    fun selfTest(sessionId: Int, reply: Messenger?) {
        callWaiting = false
        offerControl(SelfTest(sessionId, reply))
    }

    /** A recorded file, decoded on the worker with the same recognizer; a call goes first. */
    fun transcribeFile(sessionId: Int, wav: File, reply: Messenger?) {
        callWaiting = false
        offerControl(Transcribe(sessionId, wav, reply))
    }

    fun offerAudio(sessionId: Int, side: Int, pcm: ByteArray, rateHz: Int) {
        if (side !in 0..1 || pcm.isEmpty()) return
        if (!queue.offer(Audio(sessionId, side, pcm, rateHz))) {
            droppedAudio++ // full: drop and count it in the next LOAD instead of growing
        }
    }

    fun offerFlush(sessionId: Int, side: Int) {
        if (side in 0..1) offerControl(Flush(sessionId, side))
    }

    fun offerReset(sessionId: Int, side: Int, mode: Int) {
        if (side in 0..1) offerControl(Reset(sessionId, side, mode))
    }

    fun offerClose(sessionId: Int) = offerControl(Close(sessionId))

    /**
     * Ends the session without stopping the worker (the service may be
     * rebound). Stamps the idle window; the worker destroys the
     * recognizer once it has run for [IDLE_DESTROY_MS] with no session.
     */
    fun closeSession() {
        sessionId = -1
        reply = null
        if (idleSinceMs == 0L) idleSinceMs = SystemClock.elapsedRealtime()
    }

    fun shutdown() {
        if (stopped.getAndSet(true)) return
        offerControl(Close(sessionId, final = true))
        runCatching { worker.join(3_000) }
        worker.interrupt()
    }

    private fun offerControl(task: Task) {
        synchronized(queueLock) {
            while (!queue.offer(task)) {
                val evicted = queue.firstOrNull { it is Audio } ?: run {
                    droppedAudio++
                    return
                }
                queue.remove(evicted)
                droppedAudio++
            }
        }
    }

    private fun runLoop() {
        while (true) {
            val task = try {
                queue.poll(100, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                if (stopped.get()) return
                continue
            }
            if (task == null) {
                if (recognizer != null && sessionId >= 0) {
                    reportLoadIfDue()
                } else if (recognizer != null) {
                    // No session open: destroy the recognizer after the
                    // idle window. A new OPEN sets sessionId (and clears
                    // idleSinceMs) before its Load reaches this thread,
                    // so a call inside the window reuses the model.
                    val since = idleSinceMs
                    val now = SystemClock.elapsedRealtime()
                    if (since == 0L) {
                        idleSinceMs = now
                    } else if (now - since >= IDLE_DESTROY_MS) {
                        closeModelLocked()
                        idleSinceMs = 0L
                        droppedAudio = 0L
                        windowBusyMs = 0.0
                        windowStartMs = now
                    }
                }
                continue
            }
            val finalClose = task is Close && task.final
            val standsAlone = task is Load || task is SelfTest || task is Transcribe
            if (task.sessionId != sessionId && !standsAlone && !finalClose) continue
            try {
                when (task) {
                    is Load -> load(task)
                    is SelfTest -> runSelfTest(task)
                    is Transcribe -> runFile(task)
                    is Audio -> decode(task.side, task.pcm, task.rateHz)
                    is Flush -> flush(task.side)
                    is Reset -> reset(task)
                    is Close -> closeModel(task)
                }
            } catch (e: Exception) {
                val side = when (task) {
                    is Audio -> task.side
                    is Flush -> task.side
                    is Reset -> task.side
                    else -> -1
                }
                if (task is Transcribe) {
                    sendFile(task, NpuProtocol.FILE_FAILED)
                } else if (task is SelfTest) {
                    sendSelfTest(task, NpuProtocol.SELF_TEST_FAILED, 0.0)
                } else if (task is Load) {
                    send(task.reply, NpuProtocol.MSG_OPENED, task.sessionId) {
                        putBoolean(NpuProtocol.KEY_OK, false)
                        putString(NpuProtocol.KEY_ERROR, e.javaClass.simpleName)
                    }
                } else {
                    sendError(task.sessionId, side, e.javaClass.simpleName)
                }
                if (side in 0..1) broken[side] = true
            }
            if (recognizer != null) reportLoadIfDue()
            if (task is Close && stopped.get()) return
        }
    }

    /** The bench QNN setup: extracted libraries under the Hexagon loader path, binary contexts. */
    private fun load(task: Load) {
        idleSinceMs = 0L
        val existing = recognizer
        if (existing != null) {
            // Reuse inside the idle window: fresh streams and counters,
            // exactly the state a full load would leave behind.
            streams.forEachIndexed { index, stream ->
                stream?.release()
                streams[index] = existing.captionStream()
            }
            passes.fill(0)
            epochs.fill(0)
            broken.fill(false)
            droppedAudio = 0L
            windowBusyMs = 0.0
            windowStartMs = SystemClock.elapsedRealtime()
            send(task.reply, NpuProtocol.MSG_OPENED, task.sessionId) {
                putBoolean(NpuProtocol.KEY_OK, true)
            }
            return
        }
        closeModelLocked()
        val recognizer = createRecognizer()
        this.recognizer = recognizer
        streams[0] = recognizer.captionStream()
        streams[1] = recognizer.captionStream()
        passes.fill(0)
        epochs.fill(0)
        broken.fill(false)
        droppedAudio = 0L
        windowBusyMs = 0.0
        windowStartMs = SystemClock.elapsedRealtime()
        send(task.reply, NpuProtocol.MSG_OPENED, task.sessionId) {
            putBoolean(NpuProtocol.KEY_OK, true)
        }
    }

    private fun createRecognizer(): OnlineRecognizer {
        val model = when (files.pack.backend) {
            CaptionBackend.QNN -> npuModel()
            CaptionBackend.CPU -> cpuModel()
            CaptionBackend.NNAPI -> throw UnsupportedOperationException("NNAPI captions are not implemented")
        }
        return OnlineRecognizer(null, OnlineRecognizerConfig(modelConfig = model, enableEndpoint = false))
    }

    private fun npuModel(): OnlineModelConfig {
        val npuLibs = appContext.applicationInfo.nativeLibraryDir
        Os.setenv("ADSP_LIBRARY_PATH", npuLibs, true)
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                qnnConfig = QnnConfig(
                    backendLib = "$npuLibs/libQnnHtp.so",
                    contextBinary = listOf(
                        files.path(NpuModelFiles.ENCODER_BIN),
                        files.path(NpuModelFiles.DECODER_BIN),
                        files.path(NpuModelFiles.JOINER_BIN),
                    ).joinToString(","),
                    systemLib = "$npuLibs/libQnnSystem.so",
                    // Lab default on: measured busy share 71% -> 18%.
                    htpPerfMode = true,
                ),
            ),
            tokens = files.path(NpuModelFiles.TOKENS),
            numThreads = 1,
            provider = "qnn",
            modelType = "nemo_transducer",
        )
    }

    private fun cpuModel(): OnlineModelConfig {
        // The decoding threads are started by the recognizer and inherit this:
        // below the call's audio, but not the background group, which would
        // put them on the small cores only.
        Process.setThreadPriority(CPU_WORKER_NICE)
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = files.part("encoder"),
                decoder = files.part("decoder"),
                joiner = files.part("joiner"),
            ),
            tokens = files.part("tokens"),
            numThreads = NemotronTuning.THREADS,
            provider = "cpu",
            modelType = "nemo_transducer",
        )
    }

    /**
     * Two sides speaking at once, on made-up noise: one warm-up round, then the
     * time of [SELF_TEST_ROUNDS] rounds against the length of the audio. The
     * same measure as the live load, so [SELF_TEST_MAX_LOAD] leaves room for
     * the call itself. Gives way to a call between rounds.
     */
    private fun runSelfTest(task: SelfTest) {
        if (sessionId >= 0 || callWaiting) {
            sendSelfTest(task, NpuProtocol.SELF_TEST_NOT_RUN, 0.0)
            return
        }
        val model = recognizer ?: createRecognizer().also { recognizer = it }
        val test = Array(2) { model.captionStream() }
        try {
            val noise = java.util.Random(1)
            val round = FloatArray((PASS_MS * SAMPLE_RATE_HZ / 1000).toInt()) {
                noise.nextGaussian().toFloat() * 0.05f
            }
            var startedNs = 0L
            for (index in 0..SELF_TEST_ROUNDS) {
                if (callWaiting) {
                    sendSelfTest(task, NpuProtocol.SELF_TEST_NOT_RUN, 0.0)
                    return
                }
                if (index == 1) startedNs = System.nanoTime()
                for (stream in test) {
                    stream.acceptWaveform(round, SAMPLE_RATE_HZ)
                    while (model.isReady(stream)) model.decode(stream)
                }
            }
            val load = (System.nanoTime() - startedNs) / 1_000_000.0 / (SELF_TEST_ROUNDS * PASS_MS)
            Log.i(TAG, "cpu caption self test load=$load")
            val result = if (load <= SELF_TEST_MAX_LOAD) NpuProtocol.SELF_TEST_PASSED
            else NpuProtocol.SELF_TEST_TOO_SLOW
            sendSelfTest(task, result, load)
        } finally {
            test.forEach { it.release() }
            idleSinceMs = SystemClock.elapsedRealtime()
        }
    }

    /** Chunk by chunk, so a call waits for one chunk at most. */
    private fun runFile(task: Transcribe) {
        if (sessionId >= 0 || callWaiting) {
            sendFile(task, NpuProtocol.FILE_BUSY)
            return
        }
        val audio = WavAudio.read(task.wav)
        if (audio == null) {
            sendFile(task, NpuProtocol.FILE_FAILED)
            return
        }
        val model = recognizer ?: createRecognizer().also { recognizer = it }
        val stream = model.captionStream()
        try {
            val chunk = (PASS_MS * audio.rateHz / 1000).toInt()
            var at = 0
            while (at < audio.samples.size) {
                if (callWaiting) {
                    sendFile(task, NpuProtocol.FILE_BUSY)
                    return
                }
                val end = minOf(at + chunk, audio.samples.size)
                val floats = FloatArray(end - at) { audio.samples[at + it] / 32768.0f }
                stream.acceptWaveform(floats, audio.rateHz)
                while (model.isReady(stream)) model.decode(stream)
                at = end
            }
            // Same rate as the file: the engine ends the process when a stream's rate changes.
            stream.acceptWaveform(FloatArray((FLUSH_MS * audio.rateHz / 1000).toInt()), audio.rateHz)
            while (model.isReady(stream)) model.decode(stream)
            sendFile(task, NpuProtocol.FILE_TEXT, model.getResult(stream).text)
        } finally {
            stream.release()
            idleSinceMs = SystemClock.elapsedRealtime()
        }
    }

    private fun sendFile(task: Transcribe, result: Int, text: String = "") {
        send(task.reply, NpuProtocol.MSG_FILE_RESULT, task.sessionId) {
            putInt(NpuProtocol.KEY_REASON, result)
            putString(NpuProtocol.KEY_TEXT, text)
        }
    }

    private fun sendSelfTest(task: SelfTest, result: Int, load: Double) {
        send(task.reply, NpuProtocol.MSG_SELF_TEST_RESULT, task.sessionId) {
            putInt(NpuProtocol.KEY_REASON, result)
            putDouble(NpuProtocol.KEY_LOAD, load)
        }
    }

    /** One new stream with the language choice of [CAPTION_LANGUAGE]. */
    private fun OnlineRecognizer.captionStream(): OnlineStream =
        createStream("").also { stream -> CAPTION_LANGUAGE?.let { stream.setOption("language", it) } }

    private fun decode(side: Int, pcm: ByteArray, rateHz: Int) {
        val model = recognizer ?: return
        val stream = streams[side] ?: return
        if (broken[side]) return
        val shorts = ShortArray(pcm.size / 2)
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        val floats = FloatArray(shorts.size) { shorts[it] / 32768.0f }
        val startedNs = System.nanoTime()
        stream.acceptWaveform(floats, if (rateHz > 0) rateHz else SAMPLE_RATE_HZ)
        while (model.isReady(stream)) {
            model.decode(stream)
            passes[side]++
            sendText(side, model.getResult(stream).text)
        }
        windowBusyMs += (System.nanoTime() - startedNs) / 1_000_000.0
    }

    private fun flush(side: Int) {
        val model = recognizer
        val stream = streams[side]
        if (model != null && stream != null && !broken[side]) {
            val startedNs = System.nanoTime()
            stream.acceptWaveform(FloatArray(FLUSH_SAMPLES), SAMPLE_RATE_HZ)
            while (model.isReady(stream)) {
                model.decode(stream)
                passes[side]++
                sendText(side, model.getResult(stream).text)
            }
            windowBusyMs += (System.nanoTime() - startedNs) / 1_000_000.0
        }
        send(reply, NpuProtocol.MSG_FINISHED, sessionId) {
            putInt(NpuProtocol.KEY_SIDE, side)
        }
    }

    private fun reset(task: Reset) {
        val model = recognizer ?: return
        val stream = streams[task.side]
        if (task.mode == NpuProtocol.RESET_FORGET_TEXT) {
            if (stream != null && !broken[task.side]) model.reset(stream)
            epochs[task.side]++
        } else {
            stream?.release()
            streams[task.side] = model.captionStream()
            passes[task.side] = 0
            epochs[task.side]++
            broken[task.side] = false
        }
    }

    private fun closeModel(task: Close) {
        if (task.final || stopped.get()) {
            closeModelLocked()
            idleSinceMs = 0L
        } else {
            // Session over, model kept: a following session inside the
            // idle window reuses it (see load), otherwise the loop
            // destroys it when the window runs out.
            idleSinceMs = SystemClock.elapsedRealtime()
        }
        send(reply, NpuProtocol.MSG_CLOSED, task.sessionId)
    }

    private fun closeModelLocked() {
        streams.forEachIndexed { index, stream ->
            stream?.release()
            streams[index] = null
        }
        recognizer?.release()
        recognizer = null
        passes.fill(0)
        broken.fill(false)
    }

    /** Busy processing per wall second since the last report, both sides together. */
    private fun reportLoadIfDue() {
        if (sessionId < 0) return
        val now = SystemClock.elapsedRealtime()
        val wallMs = now - windowStartMs
        if (wallMs < LOAD_REPORT_MS) return
        val load = windowBusyMs / wallMs.toDouble()
        val busyMs = windowBusyMs
        windowBusyMs = 0.0
        windowStartMs = now
        send(reply, NpuProtocol.MSG_LOAD, sessionId) {
            putDouble(NpuProtocol.KEY_LOAD, load)
            putDouble(NpuProtocol.KEY_BUSY_MS, busyMs)
            putLong(NpuProtocol.KEY_DROPPED, droppedAudio)
            putLong(NpuProtocol.KEY_PASSES, passes[0] + passes[1])
        }
    }

    private fun sendText(side: Int, text: String) {
        send(reply, NpuProtocol.MSG_TEXT, sessionId) {
            putInt(NpuProtocol.KEY_SIDE, side)
            putString(NpuProtocol.KEY_TEXT, text)
            putLong(NpuProtocol.KEY_PASSES, passes[side])
            putInt(NpuProtocol.KEY_SEQ, epochs[side])
        }
    }

    private fun sendError(sessionId: Int, side: Int, category: String) {
        send(reply, NpuProtocol.MSG_ERROR, sessionId) {
            putInt(NpuProtocol.KEY_SIDE, side)
            putString(NpuProtocol.KEY_ERROR, category)
        }
    }

    private fun send(
        target: Messenger?,
        what: Int,
        sessionId: Int,
        fill: Bundle.() -> Unit = {},
    ) {
        val messenger = target ?: return
        val message = Message.obtain().apply {
            this.what = what
            data = Bundle().apply {
                putInt(NpuProtocol.KEY_SESSION, sessionId)
                fill()
            }
        }
        runCatching { messenger.send(message) }
    }

    private companion object {
        /**
         * Language given to the selected pack's streams, from the pack
         * table (part C) - see the bench comment on the pack's language.
         */
        private val CAPTION_LANGUAGE: String? = NpuModelPacks.selected().language

        const val TAG = "NpuEngine"
        const val CPU_WORKER_NICE = 5
        const val SELF_TEST_ROUNDS = 4
        const val SELF_TEST_MAX_LOAD = 0.6
        const val QUEUE_CAPACITY = 256
        const val SAMPLE_RATE_HZ = 16_000
        const val LOAD_REPORT_MS = 1_000L

        /** No session for this long: destroy the recognizer (worker thread). */
        const val IDLE_DESTROY_MS = 60_000L

        // Same numbers as EvenSteven's NemotronTuning: batch and window of the model.
        const val PASS_MS = 1_120L
        const val WINDOW_MS = 1_210L
        const val FLUSH_MS = WINDOW_MS + PASS_MS + 100L
        const val FLUSH_SAMPLES = (FLUSH_MS * SAMPLE_RATE_HZ / 1000).toInt()
    }
}
