package org.evensteven.phone.service.moonshine

import org.evensteven.phone.service.NearWriteUpEngine
import org.evensteven.phone.service.TimedPcm
import org.evensteven.phone.service.WriteUpLine
import org.evensteven.phone.service.WriteUpResult

/**
 * Turns saved audio into final lines as fast as the engine can (#834). There is
 * no queue, no keep-up check and no partial text here.
 *
 * A longer silence or skipped audio ends the stream, so that the next line
 * starts at the time it was said. Any engine failure fails the whole write-up:
 * the caller deletes the audio after [WriteUpResult.Done]. Sound that lasted
 * long enough to be speech but gave no text is reported as unheard, so that the
 * transcript shows that something is missing there.
 */
class MoonshineWriteUp(
    private val decoder: MoonshineDecoder,
    private val config: MoonshineConfig = MoonshineConfig(),
) : NearWriteUpEngine {

    override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult =
        Run(cancelled).transcribe(audio)

    private class CancelledException : RuntimeException()

    private class Line(val tMs: Long, var text: String)

    private inner class Run(private val cancelled: () -> Boolean) {
        private val gate = EnergyGate(config)
        private val done = ArrayList<WriteUpLine>()
        private val unheard = ArrayList<LongRange>()

        /** Lines of the running stream; its line ids mean nothing in the next one. */
        private val lines = LinkedHashMap<Long, Line>()
        private var engineError: String? = null
        private var handle = 0
        private var speaking = false
        private var silentMs = 0L

        /** Since the stream was started: its start, and how much of it was loud enough to be speech. */
        private var speechStartMs = 0L
        private var loudMs = 0L
        private var loudEndMs = 0L

        /** Start of the audio being decoded, or of the speech while it has no line yet. */
        private var atMs = 0L

        private val block = ShortArray(config.chunkSamples)
        private var blockCount = 0
        private var blockMs = 0L

        fun transcribe(audio: Sequence<TimedPcm>): WriteUpResult {
            var opened = false
            return try {
                decoder.setEventListener(::onEvent)
                handle = decoder.createStream()
                opened = true
                for (pcm in audio) add(pcm)
                flushBlock()
                endSpeech()
                WriteUpResult.Done(done, unheard)
            } catch (_: CancelledException) {
                WriteUpResult.Cancelled
            } catch (e: Throwable) {
                // Category only: a message could hold text of the call.
                WriteUpResult.Failed(engineError ?: e.javaClass.simpleName)
            } finally {
                // Not stopped first after a failure or cancel: that decodes once more for nothing.
                if (opened) runCatching { decoder.freeStream(handle) }
            }
        }

        private fun add(pcm: TimedPcm) {
            val expectedMs = blockMs + blockCount * 1000L / config.sampleRateHz
            if (blockCount > 0 && kotlin.math.abs(pcm.tMs - expectedMs) > config.discontinuityMs) flushBlock()
            var offset = 0
            while (offset < pcm.samples.size) {
                if (blockCount == 0) startBlock(pcm.tMs + offset * 1000L / config.sampleRateHz)
                val n = minOf(block.size - blockCount, pcm.samples.size - offset)
                pcm.samples.copyInto(block, blockCount, offset, offset + n)
                blockCount += n
                offset += n
                if (blockCount == block.size) flushBlock()
            }
        }

        /** [blockMs] still holds the end of the block before this one. */
        private fun startBlock(tMs: Long) {
            if (speaking && kotlin.math.abs(tMs - blockMs) > config.discontinuityMs) endSpeech()
            blockMs = tMs
        }

        private fun flushBlock() {
            if (cancelled()) throw CancelledException()
            if (blockCount == 0) return
            decode(block.copyOf(blockCount))
            blockMs += blockCount * 1000L / config.sampleRateHz
            blockCount = 0
        }

        private fun decode(pcm: ShortArray) {
            if (gate.isOpen(pcm)) {
                silentMs = 0L
                if (!speaking) {
                    engine { decoder.startStream(handle) }
                    speaking = true
                    atMs = blockMs
                    speechStartMs = blockMs
                    loudMs = 0L
                }
                loudMs += pcm.size * 1000L / config.sampleRateHz
                loudEndMs = blockMs + pcm.size * 1000L / config.sampleRateHz
            } else {
                if (!speaking) return
                // Short pauses are fed too: the library ends its lines there.
                silentMs += pcm.size * 1000L / config.sampleRateHz
            }
            if (lines.isNotEmpty()) atMs = blockMs
            engine { decoder.addAudio(handle, pcm, config.sampleRateHz) }
            if (silentMs >= BREAK_MS) endSpeech()
        }

        private fun endSpeech() {
            if (!speaking) return
            engine { decoder.stopStream(handle) } // completes the open lines
            speaking = false
            silentMs = 0L
            gate.reset()
            val heard = lines.values.filter { it.text.isNotBlank() }
            heard.mapTo(done) { WriteUpLine(it.tMs, it.text.trim()) }
            if (heard.isEmpty() && loudMs >= UNHEARD_MS) unheard += speechStartMs..loudEndMs
            lines.clear()
        }

        private inline fun engine(call: () -> Unit) {
            call()
            engineError?.let { throw IllegalStateException() }
        }

        private fun onEvent(event: MoonshineEvent) {
            when (event) {
                is MoonshineEvent.LineStarted -> line(event.lineId, event.text)
                is MoonshineEvent.LineTextChanged -> line(event.lineId, event.text)
                is MoonshineEvent.LineCompleted -> line(event.lineId, event.text)
                is MoonshineEvent.Error -> engineError = event.category
            }
        }

        private fun line(id: Long, text: String) {
            lines.getOrPut(id) { Line(atMs, text) }.text = text
        }
    }

    private companion object {
        /** Silence that ends a stream; shorter pauses are part of a sentence. */
        const val BREAK_MS = 1_000L

        /** Shorter sound without text (with the gate's hangover) is a cough or a click, not lost words. */
        const val UNHEARD_MS = 1_500L
    }
}
