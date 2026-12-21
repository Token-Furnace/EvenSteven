package org.evensteven.flightrecorder

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Bounded single-thread writer (issue #744 slice 1, spec B.3).
 *
 * - ONE writer thread; every record passes through it, in offer order.
 * - Bounded queue (4096 events default); a full queue drops the event and
 *   counts it; the next written record is `recorder/DROPPED {n}`.
 * - The receive path never blocks: [offer] is a non-blocking offer, a full
 *   queue means drop, never wait.
 * - Flush policy: `sms.rx`, `sms.tx`, `call.*` and `proc` events are flushed
 *   and fsynced at once; everything else every [flushIntervalMs] or
 *   [flushEventCount] events (injectable), or on explicit [flush].
 * - Mode switched off: the queue drains, pending drops are written, then the
 *   writer is flushed and closed.
 *
 * Sequence numbers are stamped from the injected [SequenceStore] at write time
 * (strictly increasing, persisted, never reused by the store itself).
 */
class FlightWriter(
    private val directory: File,
    private val boot: Long,
    private val pid: Int,
    private val sequenceStore: SequenceStore,
    private val clock: FlightClock = FlightClock.system,
    // FOOTGUN, do not rely on the default: it is System.nanoTime()/1e6, a DIFFERENT origin
    // from spec B.2's mono (SystemClock.elapsedRealtime, keeps counting in sleep). Production
    // injects elapsedRealtime (FlightRecorderHooks.start passes p.nowMonoMs()); any other
    // caller must inject an elapsedRealtime-based clock or the DROPPED record's mono is
    // incomparable. Unconfigured use is a latent API footgun by design of this default.
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val fsync: FlightFsync = FlightFsync.real,
    private val caps: FlightCaps = FlightCaps.DEFAULT,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val flushEventCount: Int = DEFAULT_FLUSH_EVENT_COUNT,
) {

    private val ring = FlightSegmentRing(directory, clock, caps)
    private val queue: ArrayBlockingQueue<FlightEvent> = ArrayBlockingQueue(queueCapacity)
    private val droppedTotal = AtomicLong(0L)
    private val pendingDrop = AtomicLong(0L)
    /** This call's barrier marker, released exactly when the writer loop consumes it. */
    private val awaitMarkerRef = AtomicReference<FlightEvent?>(null)
    /** Latch counted down exactly when this call's barrier marker was consumed. */
    private val awaitMarkerLatch = AtomicReference<CountDownLatch?>(null)
    /** id -> on-disk seq, filled at write time (spec B.2 seq is part of event identity). */
    private val writtenSeqById = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    private var running = false
    private var thread: Thread? = null

    private var writer: BufferedWriter? = null
    private var currentFile: File? = null
    private var currentBytes: Long = 0L
    private var eventsSinceFlush = 0
    private var lastFlushMs = 0L

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    /** Starts the writer thread. */
    fun start() {
        if (running) return
        running = true
        lastFlushMs = clock.nowMs()
        thread = Thread({ runLoop() }, "flightrecorder").apply { isDaemon = true; start() }
    }

    /**
     * Stops the writer: lets the queue drain, writes any pending drop record,
     * flushes and closes. The mode-off path (spec B.3).
     */
    fun stop() {
        running = false
        thread?.join(60_000)
        thread = null
    }

    // ------------------------------------------------------------------
    // record path
    // ------------------------------------------------------------------

    /**
     * Offers one event. Never blocks: returns false (and counts a drop) when
     * the queue is full. The seq is stamped from the injected [SequenceStore]
     * when the writer thread reaches the event, so a dropped event consumes no
     * sequence number and file order keeps seq strictly increasing (spec B.2).
     * Callers that need the stamped copy wait for the writer's write order; the
     * pre-writer [FlightEvent.seq] a caller sees is always 0 (unstamped).
     */
    fun offer(event: FlightEvent): Boolean {
        if (!queue.offer(event)) {
            droppedTotal.incrementAndGet()
            pendingDrop.incrementAndGet()
            return false
        }
        return true
    }

    /** Events dropped because the queue was full (ever, on this instance). */
    fun droppedCount(): Long = droppedTotal.get()

    /**
     * On-disk seq of the last written record carrying [id], or null when nothing with
     * that id has been stamped yet (spec B.2: seq is part of the event identity, so a
     * carried event must read its seq from here, not from the pre-writer copy).
     */
    fun seqWrittenFor(id: String?): Long? = id?.let { writtenSeqById[it] }

    /** Explicit flush of everything buffered so far (best effort). */
    fun flush() {
        queue.offer(FLUSH_MARKER)
    }

    /**
     * Synchronous drain barrier (spec B.3 exit-history maxSeen): offers a barrier
     * marker and waits until the writer has consumed it - the queue is FIFO and
     * single consumer, so a consumed marker means every event offered before the
     * call is already written and flushed - and until the queue is drained, then
     * flushes. Returns false when the marker could not even be offered (queue full)
     * or the wait timed out: the caller must then treat buffered records as not
     * durable and must not persist a seen-mark that assumes they are on disk.
     */
    fun flushAwait(timeoutMs: Long = 5000): Boolean {
        if (Thread.currentThread() == thread) {
            flushNow(fsyncToo = true)
            return true
        }
        val marker = FlightEvent(
            seq = Long.MIN_VALUE,
            wall = "",
            mono = 0L,
            boot = 0L,
            pid = 0,
            src = FlightSource.RECORDER,
            code = RecorderCode.MARK,
            f = emptyMap(),
        )
        val latch = CountDownLatch(1)
        awaitMarkerRef.set(marker)
        awaitMarkerLatch.set(latch)
        if (!queue.offer(marker)) {
            awaitMarkerRef.compareAndSet(marker, null)
            awaitMarkerLatch.compareAndSet(latch, null)
            return false
        }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                awaitMarkerRef.compareAndSet(marker, null)
                awaitMarkerLatch.compareAndSet(latch, null)
                return false
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            awaitMarkerRef.compareAndSet(marker, null)
            awaitMarkerLatch.compareAndSet(latch, null)
            return false
        }
        // drain: events offered behind this barrier's marker are not this call's
        // concern, but the queue must be empty before the flush so the flush does
        // not overtake anything still queued ahead of it
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!queue.isEmpty()) {
            if (System.nanoTime() >= deadline) return false
            LockSupport.parkNanos(1_000_000L)
        }
        flushNow(fsyncToo = true)
        return true
    }

    // ------------------------------------------------------------------
    // writer loop
    // ------------------------------------------------------------------

    private fun runLoop() {
        try {
            while (running || queue.isNotEmpty()) {
                val event = queue.poll(AWAKE_POLL_MS, TimeUnit.MILLISECONDS)
                if (event == null) {
                    tick()
                    continue
                }
                if (event === FLUSH_MARKER) {
                    flushNow(fsyncToo = false)
                    continue
                }
                if (event.seq == Long.MIN_VALUE && event.code == RecorderCode.MARK && event !== FLUSH_MARKER) {
                    // barrier marker (per call): flush durably, then release exactly this
                    // call's latch - a stale marker from a timed-out call never matches
                    flushNow(fsyncToo = true)
                    if (awaitMarkerRef.get() === event) {
                        awaitMarkerRef.set(null)
                        awaitMarkerLatch.getAndSet(null)?.countDown()
                    }
                    continue
                }
                try {
                    writeEvent(event)
                } catch (e: Exception) {
                    // one bad event must not kill the writer thread
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (pendingDrop.get() > 0L) writeDropRecord()
            flushNow(fsyncToo = false)
            closeStream()
        }
    }

    private fun tick() {
        if (eventsSinceFlush > 0) {
            val idle = clock.nowMs() - lastFlushMs
            if (idle >= flushIntervalMs) {
                flushNow(fsyncToo = false)
                eventsSinceFlush = 0
            }
        }
    }

    private fun writeEvent(event: FlightEvent) {
        if (pendingDrop.get() > 0L) writeDropRecord()
        val stamped = event.copy(seq = sequenceStore.next())
        if (stamped.id != null) writtenSeqById[stamped.id] = stamped.seq // filled at write time
        val line = FlightCodec.encodeLine(stamped)
        emitLine(stamped, line)
        if (isUrgent(stamped.src)) {
            flushNow(fsyncToo = true)
            eventsSinceFlush = 0
        } else {
            eventsSinceFlush++
            if (eventsSinceFlush >= flushEventCount) {
                flushNow(fsyncToo = false)
                eventsSinceFlush = 0
            }
        }
    }

    private fun writeDropRecord() {
        val n = pendingDrop.getAndSet(0L)
        if (n <= 0L) return
        val ev = FlightEvent(
            seq = sequenceStore.next(),
            wall = FlightWall.formatUtcMs(clock.nowMs()),
            mono = monoNow(),
            boot = boot,
            pid = pid,
            src = FlightSource.RECORDER,
            code = RecorderCode.DROPPED,
            f = mapOf("n" to n),
        )
        emitLine(ev, FlightCodec.encodeLine(ev))
    }

    private fun emitLine(event: FlightEvent, line: String) {
        val file = segmentFileFor(event, line)
        if (writer == null || currentFile != file) openStream(file)
        writer?.write(line)
        currentFile = file
        // NO per-event flush: non-urgent events batch (spec B.3 flushed every 5 s or
        // 64 events). The ring reads file length/mtime, so caps are enforced where the
        // buffer is pushed: flush ticks, the urgent path and explicit flushes.
    }

    private fun segmentFileFor(event: FlightEvent, line: String): File {
        val current = currentFile
        // Segment size in UTF-8 bytes (spec B.3 1 MiB cap), counted including what is
        // still buffered in the writer, not File.length() which misses it.
        val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size.toLong()
        if (current != null && currentBytes + lineBytes <= FlightCaps.SEGMENT_MAX_BYTES) {
            currentBytes += lineBytes
            return current
        }
        closeStream()
        currentBytes = lineBytes
        val next = File(directory, "fr-${boot}-${event.seq}.jsonl")
        currentFile = next
        return next
    }

    private fun openStream(file: File) {
        directory.mkdirs()
        val fos = FileOutputStream(file, true)
        writer = BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8))
    }

    private fun flushNow(fsyncToo: Boolean) {
        val w = writer ?: return
        try {
            w.flush()
            if (fsyncToo) {
                val f = currentFile
                if (f != null) fsync.fsync(f)
            }
            lastFlushMs = clock.nowMs()
        } catch (e: Exception) {
            // the record path never throws
        }
        // caps see written truth only once the buffer is pushed: enforce on every flush
        runCatching { ring.enforceCaps() }
    }

    private fun closeStream() {
        try {
            writer?.close()
        } catch (e: Exception) {
        }
        writer = null
        currentFile = null
    }

    private fun isUrgent(src: FlightSource): Boolean =
        src == FlightSource.SMS_RX || src == FlightSource.SMS_TX ||
            src.wire.startsWith("call.") || src == FlightSource.PROC

    private fun monoNow(): Long = monoClock()

    companion object {
        const val DEFAULT_QUEUE_CAPACITY: Int = 4096
        const val DEFAULT_FLUSH_INTERVAL_MS: Long = 5000
        const val DEFAULT_FLUSH_EVENT_COUNT: Int = 64

        private const val AWAKE_POLL_MS: Long = 100

        private val FLUSH_MARKER = FlightEvent(
            seq = Long.MIN_VALUE,
            wall = "",
            mono = 0L,
            boot = 0L,
            pid = 0,
            src = FlightSource.RECORDER,
            code = RecorderCode.MARK,
            f = emptyMap(),
        )
    }
}
