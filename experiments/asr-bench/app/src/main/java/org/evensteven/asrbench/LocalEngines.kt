package org.evensteven.asrbench

import ai.moonshine.voice.TranscriptEvent
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import org.json.JSONObject

/** Moonshine Medium Streaming; same arch and update interval as EvenSteven's NativeMoonshineEngine. */
class MoonshineEngine(private val dir: File) : Engine {
    override val hardware = "CPU (library carries a CPU-only ONNX Runtime)"
    override val finalMeans = "last LineCompleted event"
    private val t = ai.moonshine.voice.Transcriber()
    @Volatile private var cap: Capture? = null

    override fun load(info: JSONObject) {
        t.setUpdateInterval(0.2)
        t.addListener { e -> e.accept(object : TranscriptEvent.Visitor {
            override fun onLineStarted(event: TranscriptEvent.LineStarted) { cap?.onPartial(event.line.text.orEmpty()) }
            override fun onLineUpdated(event: TranscriptEvent.LineUpdated) { cap?.onPartial(event.line.text.orEmpty()) }
            override fun onLineTextChanged(event: TranscriptEvent.LineTextChanged) { cap?.onPartial(event.line.text.orEmpty()) }
            override fun onLineSpeakersChanged(event: TranscriptEvent.LineSpeakersChanged) = Unit
            override fun onLineCompleted(event: TranscriptEvent.LineCompleted) { cap?.onFinal(event.line.text.orEmpty()) }
            override fun onError(event: TranscriptEvent.Error) { cap?.error(event.cause.toString()) }
        }) }
        t.loadFromFiles(dir.absolutePath, ARCH_MEDIUM_STREAMING)
        check(t.isLoaded) { "transcriber reports not loaded" }
    }

    override fun run(clip: Clip, cap: Capture) {
        this.cap = cap
        val h = t.createStream(); var busy = 0.0
        try {
            t.startStream(h)
            clip.feed(cap) { from, n -> val s = now(); t.addAudioToStream(h, clip.floats(from, n), RATE); busy += now() - s }
            val s = now(); t.stopStream(h); busy += now() - s
        } finally { t.freeStream(h); this.cap = null }
        cap.busyMs = busy
    }

    override fun close() = t.close()

    companion object { const val ARCH_MEDIUM_STREAMING = 5 }
}

/** Nemotron streaming transducer. No endpointing: the text only grows. */
class NemotronEngine(private val dir: File, private val threads: Int) : Engine {
    override val hardware = "CPU (sherpa-onnx provider=cpu)"
    override val finalMeans = "last change of the growing text (the engine marks no final)"
    private lateinit var r: OnlineRecognizer

    override fun load(info: JSONObject) {
        info.put("threads", threads)
        r = OnlineRecognizer(null, OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig("$dir/encoder.int8.onnx", "$dir/decoder.int8.onnx", "$dir/joiner.int8.onnx"),
                tokens = "$dir/tokens.txt", numThreads = threads, provider = "cpu"),
            enableEndpoint = false))
    }

    override fun run(clip: Clip, cap: Capture) {
        val s = r.createStream(""); var busy = 0.0
        fun drain() { while (r.isReady(s)) r.decode(s); cap.onPartial(r.getResult(s).text.trim()) }
        clip.feed(cap) { from, n -> val a = now(); s.acceptWaveform(clip.floats(from, n), RATE); drain(); busy += now() - a }
        val a = now(); s.inputFinished(); drain(); busy += now() - a
        val changed = cap.lastChangeAt
        cap.finals += cap.partial; cap.partial = ""; cap.lastFinalAt = changed
        cap.busyMs = busy
        s.release()
    }

    override fun close() = r.release()
}

/** Whole-utterance models: decoding starts when the speech has ended; an app adds its own pause detection. */
class SherpaOfflineEngine(private val model: String, private val dir: File, private val threads: Int) : Engine {
    override val hardware = "CPU (sherpa-onnx provider=cpu)"
    override val finalMeans = "decode time only; the pause detector's wait comes on top"
    private lateinit var r: OfflineRecognizer

    override fun load(info: JSONObject) {
        info.put("threads", threads)
        val mc = if (model == "parakeet") OfflineModelConfig(
            transducer = OfflineTransducerModelConfig("$dir/encoder.int8.onnx", "$dir/decoder.int8.onnx", "$dir/joiner.int8.onnx"),
            tokens = "$dir/tokens.txt", numThreads = threads, provider = "cpu", modelType = "nemo_transducer")
        else {
            val p = model.removePrefix("whisper-")
            OfflineModelConfig(whisper = OfflineWhisperModelConfig("$dir/$p-encoder.int8.onnx", "$dir/$p-decoder.int8.onnx"),
                tokens = "$dir/$p-tokens.txt", numThreads = threads, provider = "cpu", modelType = "whisper")
        }
        r = OfflineRecognizer(null, OfflineRecognizerConfig(modelConfig = mc))
    }

    override fun run(clip: Clip, cap: Capture) = wholeUtterance(clip, cap) { x ->
        val s = r.createStream(); s.acceptWaveform(x, RATE); r.decode(s)
        r.getResult(s).text.also { s.release() }
    }

    override fun close() = r.release()
}

/** Splits at 28 s (Whisper's window is 30 s) and stamps the times. */
fun wholeUtterance(clip: Clip, cap: Capture, decode: (FloatArray) -> String) {
    val a = now(); clip.startedAt = a; if (clip.speechEnd >= 0) clip.speechEndAt = a
    var i = 0
    while (i < clip.pcm.size) {
        val n = minOf(28 * RATE, clip.pcm.size - i)
        cap.onFinal(decode(clip.floats(i, n))); i += n
    }
    cap.busyMs = now() - a
}
