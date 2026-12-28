package org.evensteven.phone.service

import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.service.nemotron.NemotronTuning
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.sip.PcmTapDirection

/**
 * One call side of the NPU captions service (#834), seen through the
 * [MoonshineDecoder] seam. Audio is enqueued to the binder (never a
 * binder call from here) and the service's growing text is applied pass
 * by pass when [poll] runs - on the caption decoder thread, so line
 * events keep their usual single-threaded delivery. The line splitting:
 * a pass with no new text ends the line, a long line is cut at a sentence
 * end.
 */
internal class NpuNemotronDecoder(
    private val direction: PcmTapDirection,
    private val session: NpuSideLink,
    private val policy: NpuRetryPolicy,
    /** The last line number used on this side in this call, see [NpuDecoders]. */
    private val lineNumbers: AtomicLong,
) : MoonshineDecoder {

    private val side: Int = if (direction == PcmTapDirection.NEAR) NpuProtocol.SIDE_NEAR else NpuProtocol.SIDE_FAR

    private var listener: ((MoonshineEvent) -> Unit)? = null
    private var streamOpen = false

    private var lineId = 0L
    private var lineOpen = false
    private var lineStart = 0
    private var seenLength = 0
    private var lastText = ""

    /** Audio was fed that no empty pass has confirmed as finished yet. */
    private var unsettledAudio = false

    /** Passes already applied, and the pass count at the last text growth. */
    private var appliedPasses = 0L
    private var passesAtLastGrowth = 0L

    /** The service's stream epoch for this side; texts of older epochs are late and dropped. */
    private var epoch = 0

    /**
     * Audio this decoder was asked to feed after the policy stopped
     * accepting events (or the session refused it). Written on the
     * decoder thread, read by the retry thread after joining that
     * thread; the retry/stop reports one [org.evensteven.phone.sip.CaptionSink]
     * gap for it unless the leg already did.
     */
    @Volatile var droppedRefused = false
        private set

    override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
        this.listener = listener
    }

    /** Drains the binder inbox now; the loop calls this every round, also while idle. */
    fun poll() {
        // The policy accepts events again after a restart. A closed session
        // belongs to the process before it: its late text or error must not
        // reach the call or fail the new session.
        if (!policy.acceptsEvents() || !streamOpen || session.isClosed()) return
        val category = session.pollError(side)
        if (category != null) {
            listener?.invoke(MoonshineEvent.Error(category))
            policy.onErrorEvent()
            return
        }
        // Re-check per pass: the policy can fail (retry/stop)
        // while this drain runs, and a late pass must not be applied
        // after that. Undrained passes stay in the session
        // inbox, where the closed session drops them.
        for (text in session.pollText(side)) {
            if (!policy.acceptsEvents()) return
            if (text.epoch == epoch) onPass(text.text, text.passes)
        }
    }

    /** Also true after a failed load: [startStream] then throws and the leg gives up. */
    override fun isReady(): Boolean {
        poll()
        return session.opened && policy.acceptsEvents()
    }

    override fun createStream(): Int = HANDLE

    /** Restarts this side in the service; on a running stream this drops its text. */
    override fun startStream(handle: Int) {
        resetLocalLine()
        epoch++
        session.clearSide(side)
        session.enqueueControl(NpuProtocol.MSG_RESET_SIDE, side, NpuProtocol.RESET_NEW_STREAM)
        streamOpen = true
    }

    override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
        poll()
        if (!policy.acceptsEvents()) {
            // The leg has already consumed this chunk from its queue;
            // remember the loss so the retry/stop reports one gap for it
            // instead of silently swallowing the audio.
            droppedRefused = true
            return
        }
        unsettledAudio = true
        val bytes = ByteArray(pcm16.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm16)
        if (!session.enqueueAudio(side, bytes, sampleRateHz)) droppedRefused = true
        poll()
    }

    /** Silence carries the last words through in the service; wait briefly for its answer. */
    override fun stopStream(handle: Int) {
        poll()
        if (unsettledAudio && policy.acceptsEvents()) awaitFlushed()
        if (streamOpen) completeLine(lastText)
    }

    override fun awaitDecoded(handle: Int): MoonshineDecoder.DecodeTime? {
        if (!policy.acceptsEvents()) return null
        val startedMs = SystemClock.elapsedRealtime()
        val answered = awaitFlushed()
        // No answer in time is the slowest result there is, not a missing one.
        val wallMs = if (answered) SystemClock.elapsedRealtime() - startedMs else NO_ANSWER_WALL_MS
        return MoonshineDecoder.DecodeTime(wallMs, NemotronTuning.FLUSH_MS)
    }

    /** False when the service did not answer in time. */
    private fun awaitFlushed(): Boolean {
        val finishedBefore = session.finishedSeq(side)
        session.enqueueControl(NpuProtocol.MSG_FLUSH, side)
        val deadline = SystemClock.elapsedRealtime() + STOP_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline &&
            session.finishedSeq(side) == finishedBefore &&
            policy.acceptsEvents() && !session.binderDead && !session.isClosed()
        ) {
            poll()
            SystemClock.sleep(5)
        }
        poll()
        return session.finishedSeq(side) != finishedBefore
    }

    override fun freeStream(handle: Int) {
        resetLocalLine()
        streamOpen = false
        session.clearSide(side)
    }

    private fun onPass(text: String, passes: Long) {
        if (passes < appliedPasses) {
            // The service restarted this stream behind our back: start over locally.
            resetLocalLine()
        }
        appliedPasses = passes
        lastText = text
        if (text.length > seenLength) {
            seenLength = text.length
            passesAtLastGrowth = passes
            splitLongLine(text)
            updateLine(line(text))
            return
        }
        if (passes > passesAtLastGrowth) {
            completeLine(text)
            unsettledAudio = false
            // Keeps the text small in long calls. Only here: nothing is being said.
            if (text.length > NemotronTuning.RESET_TEXT_CHARS) {
                epoch++
                session.enqueueControl(NpuProtocol.MSG_RESET_SIDE, side, NpuProtocol.RESET_FORGET_TEXT)
                lineStart = 0
                seenLength = 0
                lastText = ""
            }
        }
    }

    private fun splitLongLine(text: String) {
        // The full stop of the line before is no place to cut: that piece would be empty.
        while (lineStart < text.length && isLeadIn(text[lineStart])) lineStart++
        while (text.length - lineStart > NemotronTuning.MAX_LINE_CHARS) {
            val window = text.substring(lineStart, lineStart + NemotronTuning.MAX_LINE_CHARS)
            val sentenceEnd = SENTENCE_ENDS.maxOf { window.lastIndexOf(it) } + 1
            val cut = if (sentenceEnd > 0) sentenceEnd else window.lastIndexOf(' ')
            if (cut <= 0) return
            completeLine(text.substring(0, lineStart + cut))
        }
    }

    /** The engine adds the comma or full stop of the line before only when the next words come. */
    private fun line(text: String): String =
        text.substring(minOf(lineStart, text.length)).trimStart(::isLeadIn).trimEnd()

    private fun isLeadIn(c: Char): Boolean = c.isWhitespace() || c in ",.;:?!"

    private fun updateLine(text: String) {
        if (text.isEmpty()) return
        if (lineOpen) {
            listener?.invoke(MoonshineEvent.LineTextChanged(lineId, text))
        } else {
            lineOpen = true
            listener?.invoke(MoonshineEvent.LineStarted(nextLine(), text))
        }
    }

    /** Ends the line at the end of [text]; the next one starts there. */
    private fun completeLine(text: String) {
        val done = line(text)
        lineStart = text.length
        if (done.isNotEmpty()) {
            if (!lineOpen) nextLine()
            listener?.invoke(MoonshineEvent.LineCompleted(lineId, done))
        }
        lineOpen = false
    }

    private fun nextLine(): Long {
        lineId = lineNumbers.incrementAndGet()
        return lineId
    }

    private fun resetLocalLine() {
        lineOpen = false
        lineStart = 0
        seenLength = 0
        lastText = ""
        unsettledAudio = false
        appliedPasses = 0
        passesAtLastGrowth = 0
    }

    private companion object {
        const val HANDLE = 1
        const val STOP_WAIT_MS = 2_000L
        const val NO_ANSWER_WALL_MS = 60_000L
        val SENTENCE_ENDS = listOf(". ", "? ", "! ")
    }
}
