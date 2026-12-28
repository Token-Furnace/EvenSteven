package org.evensteven.asrbench

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import android.system.Os
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import org.json.JSONObject

/**
 * Qualcomm AI Hub Whisper Small (w8a16) for the Snapdragon 8 Elite for Galaxy, run by ONNX Runtime's
 * QNN provider. Encoder and decoder are compiled Hexagon programs (EPContext nodes): no other
 * provider can execute them. The QNN profile written by the run is the evidence of NPU work.
 *
 * tools/fix_npu_graph.py removed the CPU quantize/dequantize pairs around the compiled programs, so
 * cache tensors pass from step to step untouched.
 */
class WhisperNpuEngine(private val ctx: Context, private val dir: File, private val out: File) : Engine {
    override val hardware = "NPU requested (QNN HTP); proven only by qnn-*.csv and the provider profile of this run"
    override val finalMeans = "decode time only; the pause detector's wait comes on top"
    private val env = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING, "asrbench")
    private lateinit var enc: OrtSession
    private lateinit var dec: OrtSession
    private lateinit var tokens: Map<Int, ByteArray>
    private lateinit var mel: Mel
    private var steps = 0

    private fun session(part: String): OrtSession {
        val o = OrtSession.SessionOptions()
        o.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_INFO)
        o.enableProfiling("$out/ort-$part")
        o.addQnn(mapOf(
            "backend_path" to ctx.applicationInfo.nativeLibraryDir + "/libQnnHtp.so",
            "htp_performance_mode" to "burst",
            "profiling_level" to "basic",
            "profiling_file_path" to "$out/qnn-$part.csv"))
        return env.createSession("$dir/$part.onnx", o)
    }

    override fun load(info: JSONObject) {
        // The Hexagon side looks for its half of the library here.
        Os.setenv("ADSP_LIBRARY_PATH", ctx.applicationInfo.nativeLibraryDir, true)
        mel = Mel(File(dir, "mel_80x201.f32"))
        tokens = File(dir, "tokens.txt").readLines().mapNotNull { l ->
            val p = l.trim().split(" "); if (p.size == 2) p[1].toInt() to Base64.decode(p[0], Base64.DEFAULT) else null
        }.toMap()
        enc = session("encoder"); dec = session("decoder")
        info.put("ortVersion", env.version).put("decoderInputs", dec.inputNames.size)
    }

    override fun run(clip: Clip, cap: Capture) { steps = 0; wholeUtterance(clip, cap, ::decode); cap.notes.put("decoderSteps", steps) }

    private fun u8(shape: LongArray): OnnxTensor {
        val n = shape.fold(1L) { a, b -> a * b }.toInt()
        val b = ByteBuffer.allocateDirect(n); while (b.hasRemaining()) b.put(128.toByte()); b.rewind() // 128 = quantized zero
        return OnnxTensor.createTensor(env, b, shape, OnnxJavaType.UINT8)
    }

    private fun decode(x: FloatArray): String {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mel.features(x)), longArrayOf(1, 80, 3000)).use { f ->
            enc.run(mapOf("input_features_f" to f)).use { cross ->
                val fixed = HashMap<String, OnnxTensorLike>()
                for (e in cross) fixed[e.key] = e.value as OnnxTensor
                val self = HashMap<String, OnnxTensorLike>()
                for ((n, i) in dec.inputInfo) if ("_self_" in n) self[n] = u8((i.info as ai.onnxruntime.TensorInfo).shape)
                // start of transcript, English, transcribe, no timestamps
                val prompt = intArrayOf(50258, 50259, 50359, 50363)
                val mask = FloatArray(200) { -100f }
                val ids = ArrayList<Int>(); var next = prompt[0]; var prev: OrtSession.Result? = null
                try {
                    for (n in 0 until 199) {
                        mask[199 - n] = 0f
                        val ins = HashMap<String, OnnxTensorLike>(fixed); ins.putAll(self)
                        val a = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(next)), longArrayOf(1, 1))
                        val m = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), longArrayOf(1, 1, 1, 200))
                        val p = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(n)), longArrayOf(1))
                        ins["input_ids"] = a; ins["attention_mask_f"] = m; ins["position_ids"] = p
                        val r = dec.run(ins); steps++
                        a.close(); m.close(); p.close()
                        if (prev == null) self.values.forEach { (it as OnnxTensor).close() }
                        prev?.close(); prev = r
                        for (e in r) if ("_self_" in e.key) self[e.key.replace("_out", "_in")] = e.value as OnnxTensor
                        if (n + 1 < prompt.size) { next = prompt[n + 1]; continue }
                        val l = (r.get("logits_f").get() as OnnxTensor).floatBuffer
                        // Text tokens and end-of-text only; as in Whisper, end-of-text and a lone
                        // space may not come first.
                        var best = if (n + 1 == prompt.size) 0 else EOT
                        for (t in 0 until EOT) if (l.get(t) > l.get(best) && !(n + 1 == prompt.size && t == 220)) best = t
                        if (best == EOT) break
                        ids += best; next = best
                    }
                } finally { prev?.close() }
                val o = java.io.ByteArrayOutputStream(); ids.forEach { t -> tokens[t]?.let(o::write) }
                return o.toString("UTF-8").trim()
            }
        }
    }

    override fun close() {
        // Ending the profile here writes the provider of every node to files/results.
        runCatching { enc.endProfiling(); dec.endProfiling() }
        enc.close(); dec.close()
    }

    companion object { const val EOT = 50257 }
}

/** Whisper's log-mel features: 25 ms Hann window, 10 ms hop, 80 bands, padded to 30 s. */
class Mel(filters: File) {
    private val bank = FloatArray(80 * 201).also { ByteBuffer.wrap(filters.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) }
    private val win = FloatArray(400) { (0.5 - 0.5 * cos(2 * PI * it / 400)).toFloat() }
    private val c = FloatArray(400) { cos(2 * PI * it / 400).toFloat() }
    private val s = FloatArray(400) { sin(2 * PI * it / 400).toFloat() }

    fun features(x: FloatArray): FloatArray {
        val total = 480_000
        fun at(i: Int): Float { // reflected at both ends, zeros after the clip
            val k = if (i < 0) -i else if (i >= total) 2 * total - 2 - i else i
            return if (k < x.size) x[k] else 0f
        }
        val out = FloatArray(80 * 3000); val w = FloatArray(400); val pow = FloatArray(201)
        val used = minOf(3000, (x.size + 200) / 160 + 1); val floor = log10(1e-10f)
        java.util.Arrays.fill(out, floor); var top = floor
        for (f in 0 until used) {
            for (i in 0 until 400) w[i] = at(f * 160 - 200 + i) * win[i]
            for (k in 0..200) {
                var re = 0f; var im = 0f; var j = 0
                for (i in 0 until 400) { re += w[i] * c[j]; im -= w[i] * s[j]; j += k; if (j >= 400) j -= 400 }
                pow[k] = re * re + im * im
            }
            for (b in 0 until 80) {
                var e = 0f; for (k in 0..200) e += bank[b * 201 + k] * pow[k]
                val v = log10(max(e, 1e-10f)); out[b * 3000 + f] = v; if (v > top) top = v
            }
        }
        for (i in out.indices) out[i] = (max(out[i], top - 8f) + 4f) / 4f
        return out
    }
}
