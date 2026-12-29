package org.evensteven.phone.service

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.NpuModelPacks

/** Raw result of one decoded piece (#1471). */
data class CpuPiece(
    val text: String,
    val tokens: List<String>,
    val timestamps: List<Float>,
)

sealed interface CpuPieceResult {
    data class Ok(val piece: CpuPiece) : CpuPieceResult
    data object NoSpeech : CpuPieceResult
    data class Failed(val reason: FileTranscript.Reason) : CpuPieceResult
}

/**
 * Turns one 16-bit PCM WAV file/piece into text with the phone's own processor (#1471).
 * Loads OfflineRecognizer (nemo_enc_dec_ctc, 2 threads, cpu, 16 kHz, 80 features) in this
 * process, keeps the model loaded until [close]. Runs inside the :speech process so a native
 * crash never touches the app.
 */
class CpuTranscriber(
    private val context: Context,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    private val pack: NpuModelPack = NpuModelPacks.parakeetCpu()
        ?: error("parakeet CPU pack missing")

    @Volatile private var recognizer: OfflineRecognizer? = null

    fun modelDir(): File = NpuCaptionModel.modelDir(context, pack)

    fun isLoaded(): Boolean = recognizer != null

    /** Loads the recognizer once. Returns false when the model cannot be loaded. */
    fun load(): Boolean {
        if (recognizer != null) return true
        return runCatching {
            val dir = modelDir()
            val mc = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(
                    File(dir, "model.int8.onnx").absolutePath,
                    QnnConfig("", "", "", false),
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = 2,
                provider = "cpu",
                modelType = "nemo_enc_dec_ctc",
                debug = false,
            )
            recognizer = OfflineRecognizer(null, OfflineRecognizerConfig(modelConfig = mc))
            log("cpu recognizer loaded")
            true
        }.getOrElse { e ->
            log("cpu recognizer load failed ${e.javaClass.simpleName}")
            false
        }
    }

    fun close() {
        runCatching { recognizer?.release() }
        recognizer = null
    }

    /** One file/piece. The recognizer must already be loaded. */
    fun transcribe(wav: File): CpuPieceResult {
        val rec = recognizer ?: return CpuPieceResult.Failed(FileTranscript.Reason.ENGINE)
        val audio = WavAudio.read(wav) ?: return CpuPieceResult.Failed(FileTranscript.Reason.BAD_AUDIO)
        if (!audio.hasSound()) return CpuPieceResult.NoSpeech
        return decode(rec, audio)
    }

    private fun decode(rec: OfflineRecognizer, audio: WavAudio): CpuPieceResult {
        val stream: OfflineStream = rec.createStream()
        return try {
            val floats = FloatArray(audio.samples.size) { i ->
                audio.samples[i].toFloat() / Short.MAX_VALUE.toFloat()
            }
            // Pass the file's actual sample rate (voicemail is often 8 kHz); the engine resamples.
            stream.acceptWaveform(floats, audio.rateHz)
            rec.decode(stream)
            val result = rec.getResult(stream)
            val text = result.text.trim()
            if (text.isEmpty()) {
                CpuPieceResult.NoSpeech
            } else {
                CpuPieceResult.Ok(
                    CpuPiece(
                        text = text,
                        tokens = result.tokens.toList(),
                        timestamps = result.timestamps.map { it.toFloat() },
                    )
                )
            }
        } finally {
            runCatching { stream.release() }
        }
    }

    companion object {
        const val TAG = "CpuTranscriber"
    }
}
