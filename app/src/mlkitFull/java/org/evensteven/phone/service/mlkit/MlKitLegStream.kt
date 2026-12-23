package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.GapEvent
import org.evensteven.phone.sip.LegPcmWriter
import org.evensteven.phone.sip.PcmTapDirection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One pull-mode recognition stream for one leg of one call (#834,
 * DESIGN-D 4.3/4.4).
 *
 * The coordinator drain thread calls [write] with resampled 16 kHz PCM16; a
 * writer thread feeds the bytes into the leg pipe at the pace the ML Kit
 * reader consumes them. Backpressure never reaches the audio thread: [write]
 * only offers to a bounded queue (DESIGN-D's 100 ms chunks, ~1.5 s headroom)
 * and marks a gap if the queue overflows.
 *
 * Exactly one pipe + one recognition session exist at a time. A
 * discontinuity ([closeForGap]) or the call end ([closeForCallEnd]) closes
 * them exactly once; the coordinator opens a fresh stream for post-gap audio.
 * A retryable error (AICore BUSY) reopens a fresh pipe/session after a bounded
 * backoff; a terminal error reports typed unavailability and stops accepting
 * audio.
 */
class MlKitLegStream(
    private val direction: PcmTapDirection,
    private val mode: MlKitMode,
    private val emitter: MlKitCaptionEmitter,
    private val pipeFactory: LegPipeFactory,
    private val sessionFactory: RecognitionSessionFactory,
    private val status: () -> MlKitFeatureStatus = { MlKitFeatureStatus.AVAILABLE },
    private val errorSink: MlKitErrorSink = MlKitErrorSink { },
    private val backoff: MlKitBackoffPolicy = MlKitBackoffPolicy(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    queueCapacityChunks: Int = DEFAULT_QUEUE_CHUNKS,
    private val flushTimeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS,
    private val retryPollMs: Long = DEFAULT_RETRY_POLL_MS,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
) : LegPcmWriter {

    private val queue = LinkedBlockingQueue<ByteArray>(queueCapacityChunks)

    /** Empty array marker: the writer thread flushes, closes the stream and exits. */
    private val poison = ByteArray(0)

    private val closing = AtomicBoolean(false)
    private val terminated = CountDownLatch(1)
    private val handleRef = AtomicReference<StreamHandle?>(null)
    private val restartAtMs = AtomicLong(0L)
    private val busyRetries = AtomicInteger(0)
    private val terminal = AtomicBoolean(false)
    private val droppedChunks = AtomicInteger(0)
    private val dropGapReported = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)

    private val writerThread: Thread =
        Thread({ writerLoop() }, "mlkit-leg-${direction.name}")
            .apply {
                isDaemon = true
                start()
            }

    // ------------------------------------------------------------------
    // LegPcmWriter - drain thread only
    // ------------------------------------------------------------------

    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (closing.get()) return 0
        val bytes = pcm16ToBytes(samples, offset, count)
        if (!queue.offer(bytes)) {
            // Bounded headroom reached: drop the OLDEST chunk, keep the newest
            // audio, and mark the discontinuity once (DESIGN-D 4.3).
            queue.poll()
            if (queue.offer(bytes)) {
                if (dropGapReported.compareAndSet(false, true)) {
                    emitter.gap("mlkit-queue-overflow")
                }
            } else {
                droppedChunks.incrementAndGet()
            }
        }
        return count
    }

    /** Seam gap: flush-and-close this stream; the coordinator opens a new one. Never waits. */
    override fun closeForGap(gap: GapEvent) {
        requestClose(discardPending = true, wait = false)
    }

    /** Call end: flush buffered audio, close exactly once. Safe to call twice. */
    override fun closeForCallEnd() {
        requestClose(discardPending = false, wait = true)
    }

    // ------------------------------------------------------------------
    // Lifecycle (package surface for the transcriber and tests)
    // ------------------------------------------------------------------

    /** Superseded stream (a new writer replaced this leg): close without waiting. */
    fun retire() {
        requestClose(discardPending = true, wait = false)
    }

    fun requestClose(discardPending: Boolean, wait: Boolean) {
        val first = closing.compareAndSet(false, true)
        if (first) {
            if (discardPending) queue.clear()
            while (!queue.offer(poison)) queue.poll()
        }
        if (wait && !terminated.await(flushTimeoutMs, TimeUnit.MILLISECONDS)) {
            // Writer stuck on a full pipe whose reader is gone: closing the
            // session (read end) unblocks the write. Never a second close.
            forceCloseActive()
        }
    }

    fun awaitTerminated(timeoutMs: Long): Boolean =
        terminated.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun isTerminal(): Boolean = terminal.get()

    fun droppedChunkCount(): Int = droppedChunks.get()

    fun busyRetryCount(): Int = busyRetries.get()

    // ------------------------------------------------------------------
    // Writer thread
    // ------------------------------------------------------------------

    private fun writerLoop() {
        try {
            while (true) {
                // Timed poll, not take(): a concurrent drop-oldest in write()
                // may evict the poison marker, so termination is decided by
                // `closing` + an empty queue, never by the marker alone.
                val chunk = queue.poll(CLOSE_POLL_MS, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    if (closing.get() && queue.isEmpty()) break
                    continue
                }
                if (chunk === poison) break
                writeChunk(chunk)
            }
            finishStream()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            forceCloseActive()
        } finally {
            terminated.countDown()
        }
    }

    private fun writeChunk(chunk: ByteArray) {
        while (true) {
            if (terminal.get() || Thread.currentThread().isInterrupted) {
                droppedChunks.incrementAndGet()
                return
            }
            val waitMs = restartAtMs.get() - nowMs()
            if (waitMs > 0) {
                try {
                    Thread.sleep(waitMs.coerceAtMost(retryPollMs))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                continue
            }
            val handle = ensureHandle() ?: continue
            val written = runCatching { handle.pipe.writeEnd.write(chunk) }.getOrElse { -1 }
            if (written >= chunk.size) return
            // A recogniser error closes the session after it has set the retry
            // time: this failed write is its result, not a new failure.
            val errorHandled = handle.sessionClosed.get()
            closeHandle(handle, graceful = false)
            if (errorHandled) continue
            if (consecutiveFailures.incrementAndGet() > maxConsecutiveFailures) {
                terminal.set(true)
                emitter.unavailable("pipe-write-failed attempts=${consecutiveFailures.get()}")
                return
            }
            restartAtMs.set(nowMs() + retryPollMs)
        }
    }

    private fun ensureHandle(): StreamHandle? {
        handleRef.get()?.let { return it }
        val pipe = runCatching { pipeFactory.create() }.getOrElse { err ->
            if (consecutiveFailures.incrementAndGet() > maxConsecutiveFailures) {
                terminal.set(true)
                emitter.unavailable("pipe-create-failed category=${err.javaClass.simpleName}")
            }
            restartAtMs.set(nowMs() + retryPollMs)
            return null
        }
        val handle = StreamHandle(pipe)
        val session = runCatching {
            sessionFactory.start(
                readEnd = pipe.readEnd,
                onEvent = { event -> onRecognitionEvent(handle, event) },
                onFlowEnded = { handle.flowEnded.countDown() },
            )
        }.getOrNull()
        if (session == null) {
            pipe.writeEnd.close()
            if (consecutiveFailures.incrementAndGet() > maxConsecutiveFailures) {
                terminal.set(true)
                emitter.unavailable("session-start-failed")
            }
            restartAtMs.set(nowMs() + retryPollMs)
            return null
        }
        handle.session = session
        if (handle.sessionClosed.get()) {
            // An error arrived during start(): honour the close request now and
            // treat this handle as failed so the next chunk opens a fresh one.
            runCatching { session.stop() }
            runCatching { session.close() }
            pipe.writeEnd.close()
            if (restartAtMs.get() <= nowMs()) restartAtMs.set(nowMs() + retryPollMs)
            return null
        }
        handleRef.set(handle)
        consecutiveFailures.set(0)
        return handle
    }

    private fun finishStream() {
        val handle = handleRef.getAndSet(null) ?: return
        closeHandle(handle, graceful = !terminal.get())
    }

    private fun forceCloseActive() {
        handleRef.getAndSet(null)?.let { closeSession(it) }
    }

    private fun closeHandle(handle: StreamHandle, graceful: Boolean) {
        handleRef.compareAndSet(handle, null)
        if (graceful) {
            // EOF lets ML Kit flush the last segment + CompletedResponse;
            // the bounded wait keeps call end from hanging on a dead reader.
            handle.pipe.writeEnd.close()
            handle.flowEnded.await(flushTimeoutMs, TimeUnit.MILLISECONDS)
            closeSession(handle)
        } else {
            // Reader side first: a writer blocked on a full pipe unblocks with
            // an IOException, then the write end is closed exactly once.
            closeSession(handle)
            handle.pipe.writeEnd.close()
        }
    }

    private fun closeSession(handle: StreamHandle) {
        if (!handle.sessionClosed.compareAndSet(false, true)) return
        val session = handle.session
        runCatching { session?.stop() }
        runCatching { session?.close() }
    }

    // ------------------------------------------------------------------
    // Recognition events (collector thread)
    // ------------------------------------------------------------------

    private fun onRecognitionEvent(handle: StreamHandle, event: RecognitionEvent) {
        when (event) {
            is RecognitionEvent.Partial -> emitter.partial(event.text)
            is RecognitionEvent.Final -> emitter.final(event.text)
            is RecognitionEvent.AudioLevel -> emitter.audioLevel(event.level)
            RecognitionEvent.Completed -> handle.flowEnded.countDown()
            RecognitionEvent.Ignored -> Unit
            is RecognitionEvent.Error -> onRecognitionError(handle, event)
        }
    }

    private fun onRecognitionError(handle: StreamHandle, error: RecognitionEvent.Error) {
        errorSink.record(
            MlKitErrorRecord(
                tsMs = wallClockMs(),
                leg = direction.name,
                mode = mode,
                checkStatus = status(),
                errorType = error.category,
                errorCode = error.errorCode?.toString(),
                message = error.message,
                retryDelayMs = error.retryDelayMs,
            ),
        )
        val attempt = busyRetries.incrementAndGet()
        if (error.retryable && attempt <= backoff.maxRetries) {
            restartAtMs.set(nowMs() + backoff.delayFor(attempt, error.retryDelayMs))
            emitter.gap("mlkit-busy-retry")
        } else {
            terminal.set(true)
            emitter.unavailable(
                "${error.category} code=${error.errorCode ?: "none"} message=${error.message}",
            )
            emitter.gap("mlkit-terminal-error")
        }
        // Cancel the flow and close the read end: a writer blocked on the pipe
        // unblocks, then reopens after the backoff (retry) or drops (terminal).
        closeSession(handle)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun pcm16ToBytes(samples: ShortArray, offset: Int, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val sample = samples[offset + i].toInt()
            out[2 * i] = (sample and 0xFF).toByte()
            out[2 * i + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** One pipe + its recognition session; closed exactly once behind [sessionClosed]. */
    private class StreamHandle(val pipe: LegPipe) {
        @Volatile
        var session: RecognitionSession? = null
        val flowEnded = CountDownLatch(1)
        val sessionClosed = AtomicBoolean(false)
    }

    companion object {
        /** 15 x 100 ms chunks = DESIGN-D's ~1.5 s headroom. */
        const val DEFAULT_QUEUE_CHUNKS: Int = 15
        const val DEFAULT_FLUSH_TIMEOUT_MS: Long = 800L
        const val DEFAULT_RETRY_POLL_MS: Long = 50L
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES: Int = 3
        private const val CLOSE_POLL_MS: Long = 50L
    }
}
