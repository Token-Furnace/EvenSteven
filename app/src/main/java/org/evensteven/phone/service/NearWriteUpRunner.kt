package org.evensteven.phone.service

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.data.NearWriteUpQueue
import org.evensteven.phone.data.PendingNearAudio
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.WriteUpFailure

/**
 * Writes up saved sides one after the other (#834). Not during a call, not
 * while the phone is hot and not while its battery is low. The audio goes to
 * the engine in parts of about two minutes, each saved when it is done:
 * Android stops a job after some minutes, and a slow phone would never
 * finish a long call in one go.
 *
 * The text is saved before the audio is deleted. An app kill in between
 * leaves a file without a pending entry, which [NearAudioFiles.sweep]
 * deletes. Saved audio older than [MAX_AGE_MS] is given up as
 * [WriteUpFailure.TOO_OLD] - see [expireOld], which needs no cool phone.
 */
internal class NearWriteUpRunner(
    private val files: NearAudioFiles,
    private val queue: NearWriteUpQueue,
    private val engine: () -> NearWriteUpEngine?,
    private val inCall: () -> Boolean,
    private val hot: () -> Boolean,
    private val batteryLow: () -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val running = AtomicBoolean(false)
    val isRunning: Boolean get() = running.get()

    /** True when nothing is left to do; false asks for another run later. */
    fun run(stopped: () -> Boolean): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            for (entry in queue.pending() ?: return false) {
                if (files.isRecording(entry.audioId)) continue
                if (!writeUp(entry, stopped)) return false
            }
        } catch (_: Exception) {
            // The history could not be written (disk full): the attempt is counted, try later.
            return false
        } finally {
            running.set(false)
        }
        // After the flag: audio queued during this run did not schedule its own.
        return queue.pending()?.isEmpty() ?: false
    }

    /**
     * Deletes the saved audio of one call and ends its write-up (#834). Safe
     * while a run is transcribing it: that run then finds no entry and no
     * file, and writes nothing more. A call that is not pending is untouched.
     */
    fun cancel(callId: Long) {
        val entry = queue.pending()?.firstOrNull { it.callId == callId } ?: return
        // Entry first: after that no part of this audio can be saved any more,
        // and a crash before the delete leaves only a file for the sweep.
        queue.forget(callId)
        files.delete(entry.audioId)
    }

    /**
     * Gives up every entry older than [MAX_AGE_MS], whatever the phone's
     * state is (#834): a phone that stays hot, low or in calls must not keep
     * the audio longer. True when nothing is left waiting afterwards.
     */
    fun expireOld(): Boolean {
        val pending = queue.pending() ?: return false
        val now = nowMs()
        for (entry in pending) {
            if (files.isRecording(entry.audioId)) continue
            if (now - entry.createdMs > MAX_AGE_MS) {
                giveUp(entry, WriteUpFailure.TOO_OLD)
            }
        }
        return queue.pending()?.isEmpty() ?: false
    }

    private fun giveUp(entry: PendingNearAudio, failure: WriteUpFailure?) {
        queue.giveUp(entry.callId, failure)
        files.delete(entry.audioId)
    }

    /** False when it was interrupted, so that the others have to wait too. */
    private fun writeUp(entry: PendingNearAudio, stopped: () -> Boolean): Boolean {
        // Expiry first: old audio goes even while the phone is hot or busy.
        if (nowMs() - entry.createdMs > MAX_AGE_MS) {
            giveUp(entry, WriteUpFailure.TOO_OLD)
            return true
        }
        val mayPause = { inCall() || hot() || batteryLow() }
        if (stopped() || mayPause()) return false
        if (entry.attempts >= MAX_ATTEMPTS) {
            giveUp(entry, WriteUpFailure.ENGINE_FAILED)
            return true
        }
        if (!files.exists(entry.audioId)) {
            giveUp(entry, WriteUpFailure.AUDIO_DAMAGED)
            return true
        }
        queue.setAttempts(entry.callId, entry.attempts + 1)
        return try {
            // No key right now: count the attempt like any other failure, the
            // Keystore can fail for a moment; giving up stores the reason.
            val reader = files.read(entry) ?: return failed(entry, WriteUpFailure.KEY_LOST)
            reader.use { writeUp(entry, it, stopped, mayPause) }
        } catch (_: NearAudioDamaged) {
            giveUp(entry, WriteUpFailure.AUDIO_DAMAGED)
            true
        } catch (_: IOException) {
            failed(entry, WriteUpFailure.ENGINE_FAILED)
        }
    }

    /** The attempt is already counted. */
    private fun failed(entry: PendingNearAudio, failure: WriteUpFailure?): Boolean {
        if (entry.attempts + 1 >= MAX_ATTEMPTS) giveUp(entry, failure)
        return true
    }

    private fun writeUp(
        first: PendingNearAudio,
        reader: NearAudioFileReader,
        stopped: () -> Boolean,
        mayPause: () -> Boolean,
    ): Boolean {
        var entry = first
        repeat(entry.nextFrame) { reader.next() }
        val frames = ArrayList<NearAudioFrame>()
        var atEnd = false
        while (true) {
            while (!atEnd && frames.size < PART_FRAMES) {
                val frame = reader.next()
                if (frame == null) atEnd = true else frames += frame
            }
            val part = frames.take(if (atEnd) frames.size else quietCut(frames))

            var paused = false
            val cancelled = {
                // Not the phone's or the engine's fault: does not count as an attempt.
                if (!paused && mayPause()) paused = true
                paused || stopped() || !files.exists(entry.audioId)
            }
            val result = if (cancelled()) WriteUpResult.Cancelled else transcribe(part, cancelled)
            val done = when (result) {
                is WriteUpResult.Done -> result
                is WriteUpResult.Failed -> return failed(entry, failureOf(result))
                WriteUpResult.Cancelled -> {
                    if (paused) queue.setAttempts(entry.callId, entry.attempts)
                    return false
                }
            }

            val resumeMs = part.maxOfOrNull {
                when (it) {
                    is NearAudioFrame.Audio -> it.endMs
                    is NearAudioFrame.Gap -> it.endMs
                }
            }?.coerceAtLeast(entry.resumeMs) ?: entry.resumeMs
            val written = done.lines.map { segment(entry, CaptionKind.FINAL, it.text, it.tMs, it.tMs) } +
                done.unheard.map { segment(entry, CaptionKind.GAP, "", it.first, it.last) } +
                part.filterIsInstance<NearAudioFrame.Gap>()
                    .map { segment(entry, CaptionKind.GAP, "", it.tMs, it.endMs) } +
                // The frame that was being filled when the app died.
                if (atEnd && reader.cutShort) {
                    listOf(segment(entry, CaptionKind.GAP, "", resumeMs, resumeMs + FRAME_MS))
                } else {
                    emptyList()
                }
            val nextFrame = entry.nextFrame + part.size
            val saved = queue.addPart(entry, nextFrame, resumeMs, written, last = atEnd)
            // Not saved: the call or its audio was deleted meanwhile.
            if (atEnd || !saved) {
                files.delete(entry.audioId)
                return true
            }
            entry = entry.copy(nextFrame = nextFrame, resumeMs = resumeMs, attempts = 0)
            queue.setAttempts(entry.callId, 1)
            frames.subList(0, part.size).clear()
        }
    }

    private fun transcribe(part: List<NearAudioFrame>, cancelled: () -> Boolean): WriteUpResult {
        val audio = part.filterIsInstance<NearAudioFrame.Audio>()
        if (audio.isEmpty()) return WriteUpResult.Done(emptyList())
        return try {
            engine()?.transcribe(audio.asSequence().map { TimedPcm(it.tMs, it.samples) }, cancelled)
                ?: WriteUpResult.Failed("no engine", WriteUpFailure.NO_MODEL)
        } catch (e: Throwable) {
            // Native engines also fail with errors (missing library, out of memory).
            WriteUpResult.Failed(e.javaClass.simpleName, WriteUpFailure.ENGINE_FAILED)
        }
    }

    /** The stored reason for a [WriteUpResult.Failed] that does not name one itself. */
    private fun failureOf(result: WriteUpResult.Failed): WriteUpFailure =
        result.failure ?: if (result.reason.contains("model", ignoreCase = true)) {
            WriteUpFailure.NO_MODEL
        } else {
            WriteUpFailure.ENGINE_FAILED
        }

    private fun segment(
        entry: PendingNearAudio,
        kind: CaptionKind,
        text: String,
        tMs: Long,
        endMs: Long,
    ) = CaptionSegment(seq = 0, direction = entry.side, kind = kind, text = text, tMs = tMs, endMs = endMs)

    /** Number of frames to take, so that the cut is in the quietest place near the end and not in a word. */
    private fun quietCut(frames: List<NearAudioFrame>): Int =
        (frames.size - CUT_CHOICES until frames.size).minByOrNull { loudness(frames[it - 1], frames[it]) }
            ?: frames.size

    private fun loudness(before: NearAudioFrame, after: NearAudioFrame): Long {
        if (before !is NearAudioFrame.Audio || after !is NearAudioFrame.Audio) return 0
        if (after.tMs - before.endMs > NearAudioFiles.MAX_DRIFT_MS) return 0
        return before.samples.takeLast(CUT_SAMPLES).sumOf { kotlin.math.abs(it.toLong()) } +
            after.samples.take(CUT_SAMPLES).sumOf { kotlin.math.abs(it.toLong()) }
    }

    internal companion object {
        /** In a row without any part saved. */
        const val MAX_ATTEMPTS = 5

        /** A recording must not stay for ever because the phone is always hot or busy. */
        // The user is promised 24 hours. Doze can delay the expiry job by hours, so it is due earlier.
        const val MAX_AGE_MS = 18L * 60 * 60 * 1000

        const val PART_FRAMES = 120
        const val CUT_CHOICES = 15
        const val CUT_SAMPLES = NearAudioFormat.SAMPLE_RATE / 10
        const val FRAME_MS = NearAudioFormat.FRAME_SAMPLES * 1000L / NearAudioFormat.SAMPLE_RATE

        /** When the oldest waiting entry turns [WriteUpFailure.TOO_OLD], from [nowMs]. */
        fun expiryLatencyMs(oldestCreatedMs: Long, nowMs: Long): Long =
            (oldestCreatedMs + MAX_AGE_MS - nowMs).coerceAtLeast(0L)
    }
}
