package org.evensteven.phone.service.nemotron

import org.evensteven.phone.service.moonshine.MoonshineConfig
import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineEvent

/** One recognizer stream of the shared Nemotron model (#834). Used on one thread only. */
interface NemotronStream {
    fun accept(samples: FloatArray, sampleRateHz: Int)

    /** True when enough audio is buffered for one [decode] pass. */
    fun isReady(): Boolean
    fun decode()

    /** Everything recognized since the stream was opened or [reset]; it only grows. */
    fun text(): String

    /** Forgets the text and keeps the audio not decoded yet. */
    fun reset()
    fun close()
}

/**
 * Turns the ever-growing text of one Nemotron stream into the line events that
 * [org.evensteven.phone.service.moonshine.LegDecoderCore] expects (#834).
 *
 * The model has no line ends. It decodes [NemotronTuning.PASS_MS] of audio at a
 * time, so a line ends when a whole pass brought no new text, or when it gets
 * too long to read, at the last sentence end or else between two words.
 */
class NemotronDecoder(
    private val isLoadSettled: () -> Boolean,
    private val openStream: () -> NemotronStream,
) : MoonshineDecoder {

    private var listener: ((MoonshineEvent) -> Unit)? = null
    private var stream: NemotronStream? = null

    private var lineId = 0L
    private var lineOpen = false

    /** Where the current line starts in the stream's text. */
    private var lineStart = 0
    private var seenLength = 0

    /** Audio was fed that no empty pass has confirmed as finished yet. */
    private var unsettledAudio = false

    override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
        this.listener = listener
    }

    /** Also true after a failed load: [startStream] then throws and the leg gives up. */
    override fun isReady(): Boolean = isLoadSettled()

    override fun createStream(): Int = HANDLE

    /** Opens the stream; on a running one this is the core's "start over". */
    override fun startStream(handle: Int) {
        freeStream(handle)
        stream = openStream()
    }

    override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
        feed(FloatArray(pcm16.size) { pcm16[it] / 32768.0f }, sampleRateHz)
    }

    /** The last words are still in the buffer: silence pushes them through the model. */
    override fun stopStream(handle: Int) {
        if (unsettledAudio) {
            val rate = MoonshineConfig.SAMPLE_RATE_HZ
            feed(FloatArray((NemotronTuning.FLUSH_MS * rate / 1000).toInt()), rate)
        }
        stream?.let { completeLine(it.text()) }
    }

    override fun freeStream(handle: Int) {
        val old = stream
        stream = null
        lineOpen = false
        lineStart = 0
        seenLength = 0
        unsettledAudio = false
        old?.close()
    }

    private fun feed(samples: FloatArray, sampleRateHz: Int) {
        val current = stream ?: return
        try {
            unsettledAudio = true
            current.accept(samples, sampleRateHz)
            while (current.isReady()) {
                current.decode()
                onPass(current)
            }
        } catch (e: Exception) {
            // The core marks the gap and calls startStream. Never the message: it could carry text.
            listener?.invoke(MoonshineEvent.Error(e.javaClass.simpleName))
        }
    }

    private fun onPass(current: NemotronStream) {
        val text = current.text()
        if (text.length > seenLength) {
            seenLength = text.length
            splitLongLine(text)
            updateLine(line(text))
            return
        }
        completeLine(text)
        unsettledAudio = false
        // Keeps the text small in long calls. Only here: nothing is being said.
        if (text.length > NemotronTuning.RESET_TEXT_CHARS) {
            current.reset()
            lineStart = 0
            seenLength = 0
        }
    }

    private fun splitLongLine(text: String) {
        while (text.length - lineStart > NemotronTuning.MAX_LINE_CHARS) {
            val window = text.substring(lineStart, lineStart + NemotronTuning.MAX_LINE_CHARS)
            val sentenceEnd = SENTENCE_ENDS.maxOf { window.lastIndexOf(it) } + 1
            val cut = if (sentenceEnd > 0) sentenceEnd else window.lastIndexOf(' ')
            if (cut <= 0) return
            completeLine(text.substring(0, lineStart + cut))
        }
    }

    private fun line(text: String): String = text.substring(minOf(lineStart, text.length)).trim()

    private fun updateLine(text: String) {
        if (text.isEmpty()) return
        if (lineOpen) {
            listener?.invoke(MoonshineEvent.LineTextChanged(lineId, text))
        } else {
            lineOpen = true
            listener?.invoke(MoonshineEvent.LineStarted(++lineId, text))
        }
    }

    /** Ends the line at the end of [text]; the next one starts there. */
    private fun completeLine(text: String) {
        val done = line(text)
        lineStart = text.length
        if (done.isNotEmpty()) {
            if (!lineOpen) lineId++
            listener?.invoke(MoonshineEvent.LineCompleted(lineId, done))
        }
        lineOpen = false
    }

    private companion object {
        const val HANDLE = 1
        val SENTENCE_ENDS = listOf(". ", "? ", "! ")
    }
}
