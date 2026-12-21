package org.evensteven.phone.captions

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.Transcriber
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Issue #834 proof, PORTED from the throwaway proof branch onto the backend
 * branch: does ai.moonshine:moonshine-voice:0.1.6 actually RUN on an x86_64
 * emulator with the staged Medium Streaming EN models?
 *
 * Direct-stream decode (no backend wrapper): the same 6 measurements as the
 * proof - model load, two scripted TTS phrases, 12 s real speech, silence,
 * and two streams on one native Transcriber.
 *
 * Speech corpus provenance (unchanged from the proof branch, see
 * proof/README-speech-corpus.md there): piper en_US-lessac-medium (MIT)
 * synthesized and resampled to 16 kHz, plus moonshine-ai/moonshine
 * test-assets two_cities_16k.wav (CC0). WAV SHA-256s are recorded next to the
 * assets in this branch's MOONSHINE-BACKEND-NOTES.md.
 *
 * Feeds scripted speech PCM (16 kHz) in 1280-sample chunks through a streaming
 * session, records every partial/final with timestamps, measures RTF and the
 * latency to the first CORRECT partial, checks silence produces no text (raw
 * decoder and with the DESIGN-B §7 energy gate), and runs two streams on one
 * Transcriber concurrently.
 *
 * Results go to logcat (tag MOONSHINE-PROOF) and to
 * <externalFilesDir>/moonshine-proof/results.json. Nothing is asserted that was
 * not measured: a failed run fails the test, it is never reported as a pass.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class MoonshineProofPortTest {

    private data class Ev(
        val stream: Int,
        val type: String,
        val text: String,
        val tMs: Long,
        val latencyMs: Int,
    )

    private class Recorder {
        val events: MutableList<Ev> = Collections.synchronizedList(mutableListOf())
        fun on(stream: Int, type: String, text: String, latencyMs: Int) {
            events += Ev(stream, type, text, SystemClock.elapsedRealtime(), latencyMs)
        }
        fun snapshot(): List<Ev> = synchronized(events) { events.toList() }
        fun clear() = events.clear()
    }

    private class FeedStats {
        var fedSamples: Long = 0
        var wallSec: Double = 0.0
        var passWallSec: Double = 0.0
        var passAudioSec: Double = 0.0
        var pendingSec: Double = 0.0
        var passCalls: Int = 0
        var calls: Int = 0
        val audioSec: Double get() = fedSamples / SAMPLE_RATE.toDouble()
        val rtf: Double get() = if (wallSec > 0) audioSec / wallSec else 0.0
        val passRtf: Double get() = if (passWallSec > 0) passAudioSec / passWallSec else 0.0
    }

    companion object {
        private const val TAG = "MOONSHINE-PROOF"
        private const val ARCH_MEDIUM_STREAMING = 5 // JNI.MOONSHINE_MODEL_ARCH_MEDIUM_STREAMING
        private const val SAMPLE_RATE = 16000
        private const val CHUNK = 1280 // 80 ms, the frontend's frame multiple
        private const val UPDATE_INTERVAL = 0.2
        private const val ANALYSIS_MIN_WALL_SEC = 0.005
        private const val CHUNK_MS = 80
        private const val GATE_OPEN_DBFS = -45.0
        private const val GATE_CLOSE_DBFS = -50.0
        private const val GATE_HANGOVER_MS = 300

        private const val REF_P1 = "The weather in Vancouver is rainy again this afternoon."
        private const val REF_P2 = "Please send the package to the front desk before noon."
        private const val REAL_SPEECH_FILE = "two_cities_16k.wav"
        private const val REAL_SPEECH_SECONDS = 12.0

        private lateinit var context: Context
        private lateinit var transcriber: Transcriber
        private lateinit var modelDir: File
        private lateinit var speechDir: File
        private val recorder = Recorder()
        private val results = JSONObject()
        private val runs = JSONArray()
        private var loadMs: Long = 0
        private var instrumentationOk = false

        private val STOPWORDS = setOf(
            "the", "a", "an", "in", "is", "are", "was", "to", "of", "and", "on", "at",
            "it", "this", "that", "again", "before", "please", "for", "with", "by",
        )

        private fun log(msg: String) = Log.i(TAG, msg)

        private fun normWords(s: String): List<String> =
            s.lowercase()
                .replace(Regex("[^a-z0-9' ]"), " ")
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }

        private fun contentWords(s: String): List<String> = normWords(s).filter { it !in STOPWORDS }

        private fun editDistance(a: List<String>, b: List<String>): Int {
            val dp = IntArray(b.size + 1) { it }
            for (i in 1..a.size) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..b.size) {
                    val tmp = dp[j]
                    dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                    prev = tmp
                }
            }
            return dp[b.size]
        }

        private fun wer(reference: String, hypothesis: String): Double {
            val r = normWords(reference)
            if (r.isEmpty()) return 0.0
            return editDistance(r, normWords(hypothesis)).toDouble() / r.size
        }

        private val MODEL_FILES = listOf(
            "adapter.ort", "cross_kv.ort", "decoder_kv.ort", "encoder.ort",
            "frontend.model.ort", "frontend.weights.ort", "streaming_config.json", "tokenizer.bin",
        )

        private fun copyModels(ctx: Context): File {
            val dir = File(ctx.filesDir, "moonshine-proof/medium-streaming-en")
            dir.mkdirs()
            val sentinel = File(dir, ".staged")
            if (sentinel.isFile && MODEL_FILES.all { File(dir, it).isFile }) {
                log("models already staged: ${MODEL_FILES.size} files")
                return dir
            }
            for (name in MODEL_FILES) {
                val out = File(dir, name)
                // This branch stages the model set under assets/moonshine/medium-streaming-en/.
                ctx.assets.open("moonshine/medium-streaming-en/$name").use { input ->
                    out.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
                }
                log("staged $name ${out.length()} B")
            }
            sentinel.writeText(MODEL_FILES.joinToString("\n"))
            return dir
        }

        private fun copySpeech(instrContext: Context, outContext: Context): File {
            // Assets live in the TEST APK (instrumentation context); output goes to
            // the TARGET app's files dir - the instrumentation runs in the target
            // process/uid, so the test package's own files dir is not writable.
            val dir = File(outContext.filesDir, "moonshine-proof/speech")
            dir.mkdirs()
            val names = instrContext.assets.list("moonshine-proof")?.toList() ?: emptyList()
            for (name in names) {
                val out = File(dir, name)
                if (out.isFile) continue
                instrContext.assets.open("moonshine-proof/$name").use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            }
            return dir
        }

        /** Minimal RIFF parser: PCM16 mono/stereo, returns mono float samples + rate. */
        private fun readWav(file: File): Pair<FloatArray, Int> {
            val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            require(buf.limit() > 12 && String(buf.array(), 0, 4) == "RIFF") { "not RIFF: $file" }
            var pos = 12
            var channels = 1
            var rate = 0
            var bits = 16
            while (pos + 8 <= buf.limit()) {
                val id = String(buf.array(), pos, 4)
                val size = buf.getInt(pos + 4)
                val body = pos + 8
                if (id == "fmt ") {
                    channels = buf.getShort(body + 2).toInt() and 0xffff
                    rate = buf.getInt(body + 4)
                    bits = buf.getShort(body + 14).toInt() and 0xffff
                } else if (id == "data") {
                    require(bits == 16) { "only PCM16 supported, got $bits" }
                    val frames = size / (2 * channels)
                    val out = FloatArray(frames)
                    for (f in 0 until frames) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            sum += buf.getShort(body + (f * channels + c) * 2) / 32768f
                        }
                        out[f] = sum / channels
                    }
                    return out to rate
                }
                pos = body + size + (size and 1)
            }
            throw IllegalArgumentException("no data chunk in $file")
        }

        private fun readWavAsset(name: String): Pair<FloatArray, Int> {
            val f = File(speechDir, name)
            require(f.isFile) { "missing speech asset $name" }
            return readWav(f)
        }

        private fun trim(samples: FloatArray, rate: Int, seconds: Double): FloatArray {
            val n = min(samples.size, (seconds * rate).toInt())
            return samples.copyOfRange(0, n)
        }

        private fun resampleLinear(samples: FloatArray, from: Int, to: Int): FloatArray {
            if (from == to) return samples
            val n = (samples.size.toLong() * to / from).toInt()
            val out = FloatArray(n)
            for (i in 0 until n) {
                val x = i.toDouble() * from / to
                val i0 = min(x.toInt(), samples.size - 1)
                val i1 = min(i0 + 1, samples.size - 1)
                val frac = (x - i0).toFloat()
                out[i] = samples[i0] * (1 - frac) + samples[i1] * frac
            }
            return out
        }

        private fun feed(stream: Int, samples: FloatArray, stats: FeedStats) {
            var i = 0
            while (i < samples.size) {
                val n = min(CHUNK, samples.size - i)
                val chunk = FloatArray(CHUNK)
                System.arraycopy(samples, i, chunk, 0, n)
                val t0 = SystemClock.elapsedRealtimeNanos()
                transcriber.addAudioToStream(stream, chunk, SAMPLE_RATE)
                val wall = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9
                stats.calls++
                stats.wallSec += wall
                stats.pendingSec += CHUNK.toDouble() / SAMPLE_RATE
                if (wall >= ANALYSIS_MIN_WALL_SEC) {
                    stats.passCalls++
                    stats.passWallSec += wall
                    stats.passAudioSec += stats.pendingSec
                    stats.pendingSec = 0.0
                }
                stats.fedSamples += n
                i += n
            }
        }

        private fun texts(events: List<Ev>, stream: Int, type: String?): List<Ev> =
            events.filter { it.stream == stream && (type == null || it.type == type) && it.text.isNotBlank() }

        private fun firstCorrectPartialMs(events: List<Ev>, stream: Int, ref: String, t0Ms: Long): Long? {
            val target = contentWords(ref).take(2)
            if (target.isEmpty()) return null
            for (e in texts(events, stream, "partial")) {
                // The reference's first two content words appear in order in the
                // partial (offset allowed: partials often start with a stopword).
                var idx = 0
                for (w in normWords(e.text)) {
                    if (idx < target.size && w == target[idx]) idx++
                }
                if (idx == target.size) return e.tMs - t0Ms
            }
            return null
        }

        private fun runPhrase(name: String, samples: FloatArray, ref: String): JSONObject {
            recorder.clear()
            val stream = transcriber.createStream()
            transcriber.startStream(stream)
            val stats = FeedStats()
            val t0 = SystemClock.elapsedRealtime()
            feed(stream, samples, stats)
            transcriber.stopStream(stream)
            val finalMs = SystemClock.elapsedRealtime() - t0
            transcriber.freeStream(stream)
            val evs = recorder.snapshot().filter { it.stream == stream }
            val finals = texts(evs, stream, "final")
            val partials = texts(evs, stream, "partial")
            val actual = finals.joinToString(" ") { it.text }.trim()
            val latency = firstCorrectPartialMs(evs, stream, ref, t0)
            val o = JSONObject()
                .put("name", name)
                .put("reference", ref)
                .put("actual_final", actual)
                .put("partials", JSONArray(partials.map { it.text }))
                .put("partial_events", JSONArray(partials.map { JSONObject().put("t_ms", it.tMs - t0).put("text", it.text) }))
                .put("final_events", JSONArray(finals.map { JSONObject().put("t_ms", it.tMs - t0).put("text", it.text) }))
                .put("wer", if (ref.isBlank()) -1.0 else wer(ref, actual))
                .put("audio_sec", stats.audioSec)
                .put("wall_sec", stats.wallSec)
                .put("rtf", stats.rtf)
                .put("pass_calls", stats.passCalls)
                .put("pass_rtf", stats.passRtf)
                .put("latency_first_correct_partial_ms", latency ?: -1)
                .put("latency_final_ms", finalMs)
                .put("engine_last_latency_ms", finals.lastOrNull()?.latencyMs ?: -1)
            log("RUN $name ref='$ref'")
            log("RUN $name actual='$actual'")
            log("RUN $name wer=${"%.3f".format(o.getDouble("wer"))} rtf=${"%.3f".format(stats.rtf)} pass_rtf=${"%.3f".format(stats.passRtf)} first_correct_partial_ms=${latency ?: -1} final_ms=$finalMs partials=${partials.size} finals=${finals.size}")
            return o
        }

        private fun runSilence(): JSONObject {
            recorder.clear()
            val stream = transcriber.createStream()
            transcriber.startStream(stream)
            val stats = FeedStats()
            // Exactly 10 s of zeros = 125 chunks of 80 ms. (The 60 s span is the
            // acceptance length; 10 s is the proof-speed equivalent.)
            feed(stream, FloatArray(10 * SAMPLE_RATE), stats)
            transcriber.stopStream(stream)
            transcriber.freeStream(stream)
            val evs = recorder.snapshot().filter { it.stream == stream }
            val rawTextEvents = evs.count { (it.type == "partial" || it.type == "final") && it.text.isNotBlank() }
            val rawText = evs.filter { (it.type == "partial" || it.type == "final") && it.text.isNotBlank() }
                .joinToString(" | ") { "${it.type}:${it.text}" }
            // DESIGN-B §7 energy gate over the same zeros: count chunks that would be fed.
            val gate = EnergyGate()
            var gatedFed = 0
            var chunks = 0
            val pcm16 = ShortArray(CHUNK)
            repeat((10 * SAMPLE_RATE) / CHUNK) {
                val open = gate.feed(pcm16)
                if (open) gatedFed++
                chunks++
            }
            val o = JSONObject()
                .put("raw_text_events", rawTextEvents)
                .put("raw_text", rawText)
                .put("gated_chunks_fed", gatedFed)
                .put("gated_chunks_total", chunks)
                .put("rtf", stats.rtf)
            log("SILENCE raw_text_events=$rawTextEvents raw_text='$rawText' gated_chunks_fed=$gatedFed/$chunks")
            return o
        }

        private class EnergyGate {
            private var open = false
            private var hangover = 0
            private val hangoverChunks = GATE_HANGOVER_MS / CHUNK_MS

            fun feed(pcm16: ShortArray): Boolean {
                var sum = 0.0
                for (s in pcm16) sum += s.toDouble() * s
                val rms = sqrt(sum / pcm16.size)
                val dbfs = 20 * log10(rms / 32768.0 + 1e-12)
                if (dbfs >= GATE_OPEN_DBFS) {
                    open = true
                    hangover = hangoverChunks
                } else if (dbfs <= GATE_CLOSE_DBFS) {
                    if (hangover > 0) hangover-- else open = false
                }
                return open
            }
        }

        @JvmStatic
        @BeforeClass
        fun setUp() {
            context = ApplicationProvider.getApplicationContext()
            modelDir = copyModels(context)
            // The speech WAVs ship in the TEST APK, so they live in the
            // instrumentation context's assets, not the app's.
            speechDir = copySpeech(InstrumentationRegistry.getInstrumentation().context, context)
            val t0 = SystemClock.elapsedRealtime()
            transcriber = Transcriber()
            transcriber.setUpdateInterval(UPDATE_INTERVAL)
            transcriber.loadFromFiles(modelDir.absolutePath, ARCH_MEDIUM_STREAMING)
            transcriber.addListener { event ->
                event.accept(object : TranscriptEvent.Visitor {
                    override fun onLineStarted(e: TranscriptEvent.LineStarted) =
                        recorder.on(e.streamHandle, "started", e.line.text, e.line.lastTranscriptionLatencyMs)
                    override fun onLineUpdated(e: TranscriptEvent.LineUpdated) =
                        recorder.on(e.streamHandle, "updated", e.line.text, e.line.lastTranscriptionLatencyMs)
                    override fun onLineTextChanged(e: TranscriptEvent.LineTextChanged) =
                        recorder.on(e.streamHandle, "partial", e.line.text, e.line.lastTranscriptionLatencyMs)
                    override fun onLineSpeakersChanged(e: TranscriptEvent.LineSpeakersChanged) {
                        // no speaker identification in this proof
                    }
                    override fun onLineCompleted(e: TranscriptEvent.LineCompleted) =
                        recorder.on(e.streamHandle, "final", e.line.text, e.line.lastTranscriptionLatencyMs)
                    override fun onError(e: TranscriptEvent.Error) =
                        recorder.on(e.streamHandle, "error", e.cause?.toString() ?: "unknown", 0)
                })
            }
            loadMs = SystemClock.elapsedRealtime() - t0
            instrumentationOk = transcriber.isLoaded
            log("LOAD ok=${transcriber.isLoaded} ms=$loadMs update_interval=$UPDATE_INTERVAL arch=$ARCH_MEDIUM_STREAMING dir=${modelDir.absolutePath}")
            log("DEVICE fingerprint=${Build.FINGERPRINT} abis=${Build.SUPPORTED_ABIS.joinToString(",")} cores=${Runtime.getRuntime().availableProcessors()}")
            results.put("load_ms", loadMs).put("loaded", transcriber.isLoaded)
                .put("update_interval", UPDATE_INTERVAL).put("arch", ARCH_MEDIUM_STREAMING)
                .put("device", JSONObject()
                    .put("fingerprint", Build.FINGERPRINT)
                    .put("abis", Build.SUPPORTED_ABIS.joinToString(","))
                    .put("cores", Runtime.getRuntime().availableProcessors()))
        }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            try {
                if (::transcriber.isInitialized) transcriber.close()
            } catch (t: Throwable) {
                log("CLOSE error ${t}")
            }
            writeResults()
        }

        private fun writeResults() {
            try {
                results.put("runs", runs)
                val text = results.toString(2)
                File(context.filesDir, "moonshine-proof/results.json").writeText(text)
                val ext = context.getExternalFilesDir(null)
                if (ext != null) {
                    val f = File(ext, "moonshine-proof/results.json")
                    f.parentFile?.mkdirs()
                    f.writeText(text)
                    log("RESULTS written to ${f.absolutePath}")
                }
                log("RESULTS $text")
            } catch (t: Throwable) {
                log("RESULTS write failed $t")
            }
        }
    }

    @Test
    fun a_modelLoads() {
        assertTrue("moonshine transcriber did not load (see LOAD line)", instrumentationOk)
    }

    @org.junit.After
    fun persist() = writeResults()

    @Test
    fun b_phraseOneStreamsAndDecodes() {
        val (samples0, rate) = readWavAsset("p1-16k.wav")
        val samples = resampleLinear(samples0, rate, SAMPLE_RATE)
        val o = runPhrase("phrase1", samples, REF_P1)
        runs.put(o)
        assertTrue("no final text for phrase 1", o.getString("actual_final").isNotBlank())
        assertTrue("WER too high for phrase 1: ${o.getDouble("wer")}", o.getDouble("wer") <= 0.5)
    }

    @Test
    fun c_phraseTwoStreamsAndDecodes() {
        val (samples0, rate) = readWavAsset("p2-16k.wav")
        val samples = resampleLinear(samples0, rate, SAMPLE_RATE)
        val o = runPhrase("phrase2", samples, REF_P2)
        runs.put(o)
        assertTrue("no final text for phrase 2", o.getString("actual_final").isNotBlank())
        assertTrue("WER too high for phrase 2: ${o.getDouble("wer")}", o.getDouble("wer") <= 0.5)
    }

    @Test
    fun d_realSpeechSanity() {
        val (samples0, rate) = readWavAsset(REAL_SPEECH_FILE)
        val samples = trim(resampleLinear(samples0, rate, SAMPLE_RATE), SAMPLE_RATE, REAL_SPEECH_SECONDS)
        // No verbatim reference ships with this recording: report, do not grade.
        val o = runPhrase("realSpeechTwoCities12s", samples, "")
        results.put("real_speech", o)
        assertTrue("no final text for real speech", o.getString("actual_final").isNotBlank())
    }

    @Test
    fun e_silenceProducesNoText() {
        val o = runSilence()
        results.put("silence", o)
        assertTrue("raw decoder produced text on silence: ${o.getString("raw_text")}", o.getInt("raw_text_events") == 0)
        assertTrue("energy gate let silence through", o.getInt("gated_chunks_fed") == 0)
    }

    @Test
    fun f_twoStreamsConcurrently() {
        recorder.clear()
        val (a0, ar) = readWavAsset("p1-16k.wav")
        val (b0, br) = readWavAsset("p2-16k.wav")
        val a = resampleLinear(a0, ar, SAMPLE_RATE)
        val b = resampleLinear(b0, br, SAMPLE_RATE)
        val s1 = transcriber.createStream()
        val s2 = transcriber.createStream()
        transcriber.startStream(s1)
        transcriber.startStream(s2)
        val stats1 = FeedStats()
        val stats2 = FeedStats()
        val start = CountDownLatch(1)
        val t1 = Thread { start.await(); feed(s1, a, stats1) }
        val t2 = Thread { start.await(); feed(s2, b, stats2) }
        t1.start(); t2.start(); start.countDown()
        t1.join(TimeUnit.MINUTES.toMillis(5)); t2.join(TimeUnit.MINUTES.toMillis(5))
        transcriber.stopStream(s1)
        transcriber.stopStream(s2)
        transcriber.freeStream(s1)
        transcriber.freeStream(s2)
        val evs = recorder.snapshot()
        val text1 = texts(evs, s1, null).joinToString(" ") { it.text }
        val text2 = texts(evs, s2, null).joinToString(" ") { it.text }
        val w1 = normWords(text1)
        val w2 = normWords(text2)
        val contaminated1 = contentWords(REF_P2).any { it in w1 }
        val contaminated2 = contentWords(REF_P1).any { it in w2 }
        val o = JSONObject()
            .put("stream1_text", text1)
            .put("stream2_text", text2)
            .put("rtf1", stats1.rtf)
            .put("rtf2", stats2.rtf)
            .put("cross_contamination_stream1", contaminated1)
            .put("cross_contamination_stream2", contaminated2)
            .put("threads_finished", !t1.isAlive && !t2.isAlive)
        results.put("two_stream", o)
        log("TWO-STREAM s1='$text1' s2='$text2' contaminated1=$contaminated1 contaminated2=$contaminated2")
        assertTrue("both feeder threads must finish", !t1.isAlive && !t2.isAlive)
        assertTrue("stream1 got stream2's words", !contaminated1)
        assertTrue("stream2 got stream1's words", !contaminated2)
    }
}
