package org.evensteven.phone.simcap

import org.evensteven.phone.simcap.captions.*
import org.evensteven.phone.sip.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class CaptionPipelineTest {
    /**
     * Synthetic "speech-like" canned call: 4 bursts of syllables (harmonic stack
     * with a 4 Hz amplitude envelope, 150 Hz pitch) separated by 800 ms pauses.
     * Generated in code: no recorded audio of any call is stored in the repo.
     */
    private fun loadWav(): ShortArray {
        val out = ArrayList<Short>()
        repeat(4) {
            for (n in 0 until 16000 * 1500 / 1000) {
                val t = n / 16000.0
                val env = 0.5 + 0.5 * sin(2 * PI * 4 * t)
                var v = 0.0
                for (h in 1..6) v += sin(2 * PI * 150 * h * t) / h
                out += (3500 * env * v).toInt().coerceIn(-32768, 32767).toShort()
            }
            repeat(16000 * 800 / 1000) { out += 0 }
        }
        return out.toShortArray()
    }
    private fun tone(ms: Int, rate: Int = 16000, amp: Int = 4000, hz: Double = 440.0) =
        ShortArray(rate * ms / 1000) { (amp * sin(2 * PI * hz * it / rate)).toInt().toShort() }

    private class Rec : UtteranceRecognizer {
        val seen = ArrayList<Int>()
        override fun availability(): String? = null
        override fun transcribe(pcm16k: ShortArray): String { seen += pcm16k.size; return "utt${seen.size}" }
    }
    private class Listen : TranscriptionListener {
        val finals = ArrayList<Pair<PcmTapDirection, String>>(); val unavailable = ArrayList<UnavailableReason>()
        override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) {}
        override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) { finals += direction to text }
        override fun onUnavailable(reason: UnavailableReason) { unavailable += reason }
    }

    @Test fun cannedCallAudioProducesUtterancesAndNoneFromSilence() {
        val pcm = loadWav(); assertEquals(16000 * 9200 / 1000, pcm.size)
        val rec = Rec(); val l = Listen()
        val eng = TranscriptionEngine(listOf(ChunkedAsrTranscriber(TranscriptionBackendId.WHISPER_CPP, rec, l)), l)
        eng.start()
        var i = 0
        while (i < pcm.size) { val n = minOf(320, pcm.size - i); eng.pushPcm(PcmTapDirection.FAR, pcm.copyOfRange(i, i + n), 16000); i += n }
        eng.pushPcm(PcmTapDirection.NEAR, ShortArray(16000 * 3), 16000)   // silent uplink: nothing
        eng.stop()
        assertEquals(4, rec.seen.size)
        assertTrue(l.finals.all { it.first == PcmTapDirection.FAR })
        assertTrue(rec.seen.all { it <= 15 * 16000 })
        assertTrue(l.unavailable.isEmpty())
    }

    @Test fun segmenterCutsOnPauseAndDropsClicks() {
        val got = ArrayList<Int>()
        val seg = UtteranceSegmenter(onUtterance = { got += it.size })
        seg.push(tone(1000)); seg.push(ShortArray(16000)); seg.push(tone(1000)); seg.push(ShortArray(16000))
        seg.push(tone(100)); seg.push(ShortArray(16000))   // 100 ms click < 250 ms min
        assertEquals(2, got.size)
        assertTrue(got.all { it in 16000..(16000 * 1.8).toInt() })
    }

    @Test fun segmenterForceCutsLongSpeechAndFlushes() {
        val got = ArrayList<Int>()
        val seg = UtteranceSegmenter(maxUtteranceMs = 2000, onUtterance = { got += it.size })
        seg.push(tone(5000)); seg.flush()
        assertEquals(3, got.size)
    }

    @Test fun resamplerHitsExpectedLengthAndKeepsTone() {
        val r = PcmUtil.Resampler(48000)
        val out = ArrayList<Short>()
        val input = tone(1000, rate = 48000, amp = 8000)
        var i = 0
        while (i < input.size) { val n = minOf(960, input.size - i); out += r.process(input.copyOfRange(i, i + n)).toList(); i += n }
        assertTrue("len=${out.size}", out.size in 15900..16000)
        val rms = PcmUtil.rms(out.toShortArray()); assertTrue("rms=$rms", rms in 4800.0..6500.0) // 8000/sqrt2=5657
        assertEquals(8000, PcmUtil.Resampler(16000).process(ShortArray(8000)).size)
    }

    @Test fun mixedAndSideLabelsInStore() {
        val st = CaptionStore(clock = { 1L })
        st.add(PcmTapDirection.FAR, "hello", true); st.add(PcmTapDirection.NEAR, "hi", true)
        assertEquals(listOf(Speaker.FAR, Speaker.NEAR), st.snapshot().map { it.speaker })
        st.markMixed(true); st.add(PcmTapDirection.FAR, "both", false)
        assertEquals(Speaker.BOTH, st.snapshot().last().speaker)
        st.add(PcmTapDirection.FAR, "both 2", false)    // partial replaces partial
        assertEquals(3, st.snapshot().size)
    }

    @Test fun unavailableRecognizerIsReportedNotFaked() {
        val l = Listen()
        val rec = object : UtteranceRecognizer { override fun availability() = "native runtime not bundled"; override fun transcribe(pcm16k: ShortArray) = "" }
        TranscriptionEngine(listOf(ChunkedAsrTranscriber(TranscriptionBackendId.WHISPER_CPP, rec, l)), l).start()
        assertTrue(l.unavailable.last() is UnavailableReason.AllBackends)
        assertEquals("native runtime not bundled", (l.unavailable.first() as UnavailableReason.Backend).reason)
    }
}
