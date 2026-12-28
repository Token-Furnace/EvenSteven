package org.evensteven.phone.service.npu

import android.os.Process
import android.system.Os
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.NpuModelPack

/**
 * The one way a caption recognizer is set up (#834, #1543): the calls' engine
 * and the check harness both use it, so the harness measures what a call gets.
 * Loads native code: `:npu` process or the harness only.
 */
internal object CaptionRecognizers {

    private const val CPU_WORKER_NICE = 5

    /** [libs] is the folder of the app's native libraries, [part] gives the path of one model file. */
    fun create(pack: NpuModelPack, libs: String, part: (String) -> String): OnlineRecognizer {
        val model = when (pack.backend) {
            CaptionBackend.QNN -> npuModel(libs, part)
            CaptionBackend.CPU -> cpuModel(part)
            CaptionBackend.NNAPI -> throw UnsupportedOperationException("NNAPI captions are not implemented")
        }
        return OnlineRecognizer(null, OnlineRecognizerConfig(modelConfig = model, enableEndpoint = false))
    }

    /** One new stream with the pack's language choice. */
    fun stream(recognizer: OnlineRecognizer, language: String?): OnlineStream =
        recognizer.createStream("").also { stream -> language?.let { stream.setOption("language", it) } }

    /** [recognizer] as [SpeechSpeedTest] drives it. */
    fun testStream(recognizer: OnlineRecognizer, language: String?): SpeechSpeedTest.Stream =
        object : SpeechSpeedTest.Stream {
            private val stream = stream(recognizer, language)

            override fun decode(samples: FloatArray, rateHz: Int) {
                stream.acceptWaveform(samples, rateHz)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
            }

            override fun text(): String = recognizer.getResult(stream).text
            override fun release() = stream.release()
        }

    /** Loads the Qualcomm driver libraries; throws when this phone has no usable driver. */
    fun loadNpuDriver(libs: String) {
        Os.setenv("ADSP_LIBRARY_PATH", libs, true)
        System.load(File(libs, "libQnnSystem.so").absolutePath)
        System.load(File(libs, "libQnnHtp.so").absolutePath)
    }

    /** The bench QNN setup: extracted libraries under the Hexagon loader path, binary contexts. */
    private fun npuModel(libs: String, part: (String) -> String): OnlineModelConfig {
        Os.setenv("ADSP_LIBRARY_PATH", libs, true)
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                qnnConfig = QnnConfig(
                    backendLib = "$libs/libQnnHtp.so",
                    contextBinary = listOf(part("encoder"), part("decoder"), part("joiner")).joinToString(","),
                    systemLib = "$libs/libQnnSystem.so",
                    // Lab default on: measured busy share 71% -> 18%.
                    htpPerfMode = true,
                ),
            ),
            tokens = part("tokens"),
            numThreads = 1,
            provider = "qnn",
            modelType = "nemo_transducer",
        )
    }

    private fun cpuModel(part: (String) -> String): OnlineModelConfig {
        // The decoding threads are started by the recognizer and inherit this:
        // below the call's audio, but not the background group, which would
        // put them on the small cores only.
        Process.setThreadPriority(CPU_WORKER_NICE)
        return OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = part("encoder"),
                decoder = part("decoder"),
                joiner = part("joiner"),
            ),
            tokens = part("tokens"),
            numThreads = NemotronTuning.THREADS,
            provider = "cpu",
            modelType = "nemo_transducer",
        )
    }
}
