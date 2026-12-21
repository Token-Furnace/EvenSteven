package org.evensteven.phone.simcap.captions

import org.evensteven.phone.simcap.PcmUtil

/**
 * Energy-based utterance cutter for one audio side at 16 kHz. Chunk-based
 * recognisers (whisper.cpp) want utterance-sized buffers, not a firehose.
 * A frame is "speech" when its RMS >= [speechRms]; an utterance ends after
 * [hangoverMs] of non-speech, or is force-cut at [maxUtteranceMs]; utterances
 * with less than [minUtteranceMs] of voiced audio are dropped as clicks.
 * [partialEveryMs] > 0 additionally emits growing snapshots for live partials.
 */
class UtteranceSegmenter(
    private val sampleRate: Int = PcmUtil.ASR_RATE,
    private val speechRms: Double = 300.0,
    private val hangoverMs: Int = 600,
    private val minUtteranceMs: Int = 250,
    private val maxUtteranceMs: Int = 15_000,
    private val partialEveryMs: Int = 0,
    private val frameMs: Int = 20,
    private val onPartial: (ShortArray) -> Unit = {},
    private val onUtterance: (ShortArray) -> Unit,
) {
    private val frameLen = sampleRate * frameMs / 1000
    private var pending = ShortArray(0)
    private var utt = ArrayList<ShortArray>()
    private var uttSamples = 0
    private var silentRun = 0
    private var sinceLastPartial = 0
    private var inSpeech = false

    fun push(samples: ShortArray) {
        val data = pending + samples
        var off = 0
        while (data.size - off >= frameLen) {
            handleFrame(data.copyOfRange(off, off + frameLen))
            off += frameLen
        }
        pending = data.copyOfRange(off, data.size)
    }

    /** Flush at call end: emit an open utterance if long enough. */
    fun flush() {
        if (pending.isNotEmpty() && inSpeech) { utt += pending; uttSamples += pending.size }
        pending = ShortArray(0)
        finish()
    }

    private fun handleFrame(f: ShortArray) {
        val speech = PcmUtil.rms(f) >= speechRms
        if (!inSpeech) {
            if (!speech) return
            inSpeech = true
        }
        utt += f; uttSamples += f.size
        if (speech) silentRun = 0 else silentRun += f.size
        sinceLastPartial += f.size
        if (partialEveryMs > 0 && sinceLastPartial >= sampleRate * partialEveryMs / 1000 && silentRun == 0) {
            sinceLastPartial = 0
            onPartial(concat())
        }
        if (silentRun >= sampleRate * hangoverMs / 1000 || uttSamples >= sampleRate * maxUtteranceMs / 1000) finish()
    }

    private fun concat(): ShortArray {
        val out = ShortArray(uttSamples); var o = 0
        for (f in utt) { System.arraycopy(f, 0, out, o, f.size); o += f.size }
        return out
    }

    private fun finish() {
        if (!inSpeech) return
        val voiced = uttSamples - silentRun
        val all = concat()
        utt = ArrayList(); uttSamples = 0; silentRun = 0; sinceLastPartial = 0; inSpeech = false
        if (voiced.toLong() * 1000 / sampleRate >= minUtteranceMs) onUtterance(all)
    }
}
