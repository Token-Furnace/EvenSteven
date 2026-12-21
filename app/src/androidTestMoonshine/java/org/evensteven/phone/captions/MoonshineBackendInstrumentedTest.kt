package org.evensteven.phone.captions

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.service.MoonshineTranscriber
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Issue #834 backend-level instrumented test: feeds [PcmChunk]s (as the
 * foundation's drain delivers them) through the real [MoonshineTranscriber]
 * on a device/emulator with the model staged, and asserts keyed captions come
 * out of the [CaptionSink] contract.
 *
 * Scripted audio: the same TTS corpus as the Moonshine proof branch
 * (p1-16k.wav, piper en_US-lessac-medium, MIT, resampled to 16 kHz; WAV
 * SHA-256 recorded in MOONSHINE-BACKEND-NOTES.md).
 *
 * Nothing is asserted that was not measured: a silent model gives an empty
 * final and the test FAILS, never reports success.
 */
@RunWith(AndroidJUnit4::class)
class MoonshineBackendInstrumentedTest {

    private class RecordingSink : CaptionSink {
        data class Partial(val key: CaptionKey, val text: String)
        data class Final(val key: CaptionKey, val text: String)
        data class Gap(val key: CaptionKey, val category: String)

        val partials = Collections.synchronizedList(mutableListOf<Partial>())
        val finals = Collections.synchronizedList(mutableListOf<Final>())
        val gaps = Collections.synchronizedList(mutableListOf<Gap>())
        val finalLatch = CountDownLatch(1)

        override fun onPartial(key: CaptionKey, text: String) {
            partials += Partial(key, text)
        }

        override fun onFinal(key: CaptionKey, text: String) {
            finals += Final(key, text)
            finalLatch.countDown()
        }

        override fun onGap(key: CaptionKey, category: String) {
            gaps += Gap(key, category)
        }
    }

    companion object {
        private const val TAG = "MOONSHINE-BACKEND"
        private const val SAMPLE_RATE = 16000
        private const val DRAIN_CHUNK = 1024 // what the foundation drain delivers
        private const val REF_P1 = "The weather in Vancouver is rainy again this afternoon."
        private const val WAIT_FINAL_SEC = 120L

        private fun log(msg: String) = Log.i(TAG, msg)

        private fun normWords(s: String): List<String> =
            s.lowercase().replace(Regex("[^a-z0-9' ]"), " ").split(Regex("\\s+"))
                .filter { it.isNotBlank() }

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

        /** Minimal RIFF parser: PCM16 mono, returns interleaved-mono samples. */
        private fun readWavAsset(name: String): ShortArray {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            val bytes = assets.open("moonshine-proof/$name").use { it.readBytes() }
            val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var channels = 1
            while (pos + 8 <= buf.limit()) {
                val id = String(buf.array(), pos, 4)
                val size = buf.getInt(pos + 4)
                val body = pos + 8
                if (id == "fmt ") {
                    channels = buf.getShort(body + 2).toInt() and 0xffff
                } else if (id == "data") {
                    val frames = size / (2 * channels)
                    val out = ShortArray(frames)
                    for (f in 0 until frames) out[f] = buf.getShort(body + f * channels * 2)
                    return out
                }
                pos = body + size + (size and 1)
            }
            throw IllegalArgumentException("no data chunk in $name")
        }
    }

    @Test
    fun backendDecodesScriptedPhraseAndIgnoresSilence() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sink = RecordingSink()
        val transcriber = MoonshineTranscriber(
            context = context,
            sink = sink,
            nowMs = SystemClock::elapsedRealtime,
        )

        val availability = transcriber.isAvailable()
        log("AVAILABILITY available=${availability.available} reason=${availability.reason}")
        assertTrue("backend unavailable: ${availability.reason}", availability.available)

        val prepareStart = SystemClock.elapsedRealtime()
        val prepared = transcriber.prepare()
        log(
            "PREPARE available=${prepared.available} reason=${prepared.reason} " +
                "ms=${SystemClock.elapsedRealtime() - prepareStart}"
        )
        assertTrue("prepare failed: ${prepared.reason}", prepared.available)

        transcriber.start()
        try {
            val t0 = SystemClock.elapsedRealtime()
            var fed = 0
            var seq = 0L

            fun push(samples: ShortArray) {
                transcriber.pushPcm(
                    PcmChunk(
                        callKey = "instrumented-call",
                        direction = PcmTapDirection.NEAR,
                        generation = 1L,
                        startSeq = seq,
                        samples = samples,
                        capturedAtMs = t0 + fed * 1000L / SAMPLE_RATE,
                    )
                )
                fed += samples.size
                seq += samples.size
                // Feed at roughly the drain pace; the backend queue holds 1.44 s.
                Thread.sleep(8)
            }

            // 1) Silence first: 10 s of zeros must produce nothing at all
            // (energy gate + model), and no keep-up pause (silence is free).
            repeat(10 * SAMPLE_RATE / DRAIN_CHUNK) { push(ShortArray(DRAIN_CHUNK)) }
            Thread.sleep(1000)
            log(
                "SILENCE finals=${sink.finals.size} partials=${sink.partials.size} gaps=${sink.gaps.size}"
            )
            assertEquals("silence must produce no final", 0, sink.finals.size)
            assertEquals("silence must produce no partial", 0, sink.partials.size)
            assertEquals("silence must not pause the leg", 0, sink.gaps.size)

            // 2) Scripted speech through the same PUSH path.
            val pcm = readWavAsset("p1-16k.wav")
            var off = 0
            while (off < pcm.size) {
                val n = min(DRAIN_CHUNK, pcm.size - off)
                push(pcm.copyOfRange(off, off + n))
                off += n
            }

            val gotFinal = sink.finalLatch.await(WAIT_FINAL_SEC, TimeUnit.SECONDS)
            assertTrue("no final caption within ${WAIT_FINAL_SEC}s", gotFinal)
            // Multiple finals can complete for one phrase (VAD segments); the
            // honest aggregate is the whole transcript in emit order.
            val transcript = sink.finals.joinToString(" ") { it.text }.trim()
            val w = wer(REF_P1, transcript)
            log(
                "PHRASE transcript='$transcript' wer=${"%.3f".format(w)} " +
                    "partials=${sink.partials.size} finals=${sink.finals.size} gaps=${sink.gaps.size}"
            )
            assertTrue("empty transcript", transcript.isNotBlank())
            assertTrue("WER too high: $w for '$transcript'", w <= 0.5)

            // Replace-by-id: partial revisions per utterance are strictly increasing.
            for ((utterance, events) in sink.partials.groupBy { it.key.engineUtteranceId }) {
                val revisions = events.map { it.key.revision }
                assertEquals(
                    "utterance $utterance revisions must be strictly increasing",
                    revisions.sorted().distinct(),
                    revisions,
                )
            }
            assertNotNull("final keys carry the engine utterance id", sink.finals.firstOrNull()?.key)
        } finally {
            transcriber.stop()
            log(
                "STOP done finals=${sink.finals.size} partials=${sink.partials.size} gaps=${sink.gaps.size}"
            )
        }
    }
}
