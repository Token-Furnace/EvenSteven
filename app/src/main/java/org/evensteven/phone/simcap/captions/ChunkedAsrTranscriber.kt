package org.evensteven.phone.simcap.captions

import org.evensteven.phone.simcap.PcmUtil
import org.evensteven.phone.sip.BackendAvailability
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener

/** A one-shot recogniser for an utterance of 16 kHz mono PCM (whisper.cpp JNI would implement this). */
interface UtteranceRecognizer {
    /** null = available, else the honest reason it is not. */
    fun availability(): String?
    fun transcribe(pcm16k: ShortArray): String
}

/**
 * Adapts a chunk recogniser to the spike's [Transcriber] contract: per
 * direction it resamples to 16 kHz, cuts utterances with [UtteranceSegmenter]
 * and reports each recognised utterance via [TranscriptionListener.onFinal].
 * Recognition runs synchronously on the caller's thread (a worker, never UI).
 */
class ChunkedAsrTranscriber(
    override val id: TranscriptionBackendId,
    private val recognizer: UtteranceRecognizer,
    private val listener: TranscriptionListener,
    private val segmenterFactory: (onUtt: (ShortArray) -> Unit) -> UtteranceSegmenter =
        { cb -> UtteranceSegmenter(onUtterance = cb) },
) : Transcriber {
    private class Lane(val seg: UtteranceSegmenter, val res: PcmUtil.Resampler?, val rate: Int)
    private val lanes = HashMap<PcmTapDirection, Lane>()
    private var started = false

    override fun isAvailable(): BackendAvailability {
        val why = recognizer.availability()
        return BackendAvailability(id, why == null, why)
    }

    override fun start() { started = true }

    override fun stop() {
        if (!started) return
        started = false
        lanes.values.forEach { runCatching { it.seg.flush() } }
        lanes.clear()
    }

    override fun pushPcm(direction: PcmTapDirection, frames: ShortArray, sampleRateHz: Int) {
        if (!started) return
        val lane = lanes.getOrPut(direction) {
            Lane(
                segmenterFactory { utt -> emit(direction, utt) },
                if (sampleRateHz == PcmUtil.ASR_RATE) null else PcmUtil.Resampler(sampleRateHz),
                sampleRateHz,
            )
        }
        lane.seg.push(lane.res?.process(frames) ?: frames)
    }

    private fun emit(direction: PcmTapDirection, utt: ShortArray) {
        val text = try { recognizer.transcribe(utt).trim() } catch (_: Throwable) { return }
        if (text.isNotEmpty()) listener.onFinal(id, direction, text)
    }
}
