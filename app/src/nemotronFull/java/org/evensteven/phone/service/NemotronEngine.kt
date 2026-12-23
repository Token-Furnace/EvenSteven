package org.evensteven.phone.service

import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotron.NemotronStream
import org.evensteven.phone.service.nemotron.NemotronTuning

/**
 * The one loaded model of a call (#834). It is freed only when a close was
 * requested, the load is over and no decoding thread is left, so native code
 * never runs on a freed model. [decodingStarted]/[decodingEnded] are counted
 * (#834, Task A): the process-wide holder shares one engine between calls,
 * so one call ending must not release the model under another still decoding.
 */
internal class NemotronEngine(
    private val files: NemotronModelFiles,
    private val log: (String) -> Unit,
) {
    private val lock = Any()
    private val loaded = CountDownLatch(1)
    private var recognizer: OnlineRecognizer? = null
    private var loadStarted = false
    private var decodingCount = 0
    private var closeRequested = false

    /** Loads once, on its own thread; later calls do nothing. */
    fun startLoad() {
        synchronized(lock) {
            if (loadStarted || closeRequested) return
            loadStarted = true
        }
        Thread({
            val startedNs = System.nanoTime()
            val result = runCatching { load() }
            synchronized(lock) { recognizer = result.getOrNull() }
            loaded.countDown()
            log(
                "model load ok=${result.isSuccess} ms=${(System.nanoTime() - startedNs) / 1_000_000}" +
                    (result.exceptionOrNull()?.let { " category=${it.javaClass.simpleName}" } ?: "")
            )
            closeIfUnused()
        }, "nemotron-model-load").apply { isDaemon = true }.start()
    }

    private fun load() = OnlineRecognizer(
        null,
        OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    files.path(NemotronModelFiles.ENCODER),
                    files.path(NemotronModelFiles.DECODER),
                    files.path(NemotronModelFiles.JOINER),
                ),
                tokens = files.path(NemotronModelFiles.TOKENS),
                numThreads = NemotronTuning.THREADS,
                provider = "cpu",
            ),
            enableEndpoint = false,
        ),
    )

    /** True once the load is over, whether it worked or not. */
    fun loadSettled(): Boolean = loaded.count == 0L

    fun awaitLoaded(): Boolean {
        loaded.await(LOAD_TIMEOUT_S, TimeUnit.SECONDS)
        return synchronized(lock) { recognizer != null }
    }

    fun openStream(): NemotronStream {
        val model = synchronized(lock) { recognizer } ?: throw IllegalStateException("model not loaded")
        val stream = model.createStream("")
        // Nemotron 3.5 is multilingual: leave the language unset and it
        // auto-detects per decode, which can flip on short fragments.
        // Captions here are English (#834 replaced the English-only pack),
        // so pin each stream to English when the runtime supports it; a
        // runtime without the option ignores it and falls back to auto.
        runCatching { stream.setOption("language", "en") }
        return SherpaStream(model, stream)
    }

    fun decodingStarted() = synchronized(lock) { decodingCount++ }

    fun decodingEnded() {
        synchronized(lock) { if (decodingCount > 0) decodingCount-- }
        closeIfUnused()
    }

    fun requestClose() {
        synchronized(lock) {
            closeRequested = true
            // No load will follow, so nobody may wait for one.
            if (!loadStarted) loaded.countDown()
        }
        closeIfUnused()
    }

    private fun closeIfUnused() {
        val unused = synchronized(lock) {
            if (!closeRequested || decodingCount > 0) return
            recognizer.also { recognizer = null }
        }
        unused?.release()
    }

    private class SherpaStream(
        private val model: OnlineRecognizer,
        private val stream: OnlineStream,
    ) : NemotronStream {
        override fun accept(samples: FloatArray, sampleRateHz: Int) = stream.acceptWaveform(samples, sampleRateHz)
        override fun isReady(): Boolean = model.isReady(stream)
        override fun decode() = model.decode(stream)
        override fun text(): String = model.getResult(stream).text
        override fun reset() = model.reset(stream)
        override fun close() = stream.release()
    }

    companion object {
        private const val LOAD_TIMEOUT_S = 60L

        fun libraryLoads(): Boolean = runCatching { System.loadLibrary("sherpa-onnx-jni") }.isSuccess
    }
}
