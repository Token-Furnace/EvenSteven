package org.evensteven.flightrecorder

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val fsync: FlightFsync = FlightFsync.real,
    private val caps: FlightCaps = FlightCaps.DEFAULT,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val flushEventCount: Int = DEFAULT_FLUSH_EVENT_COUNT,
) {

    private val ring = FlightSegmentRing(directory, clock, caps)
    private val queue: ArrayBlockingQueue<FlightEvent> = ArrayBlockingQueue(queueCapacity)
    private val offerLock = Any()
    private val droppedTotal = AtomicLong(0L)
    private val pendingDrop = AtomicLong(0L)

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
     * Offers one event. Never blocks: returns null (and counts a drop) when the
     * queue is full. The seq is stamped from the injected [SequenceStore] under
     * the offer lock BEFORE the event is enqueued, so the stamped copy is visible
     * to the caller (spec B.7 carried events carry their real seq) and the queue
     * preserves stamp order: the writer thread writes FIFO, so file order keeps
     * seq strictly increasing.
     */
    fun offerStamped(event: FlightEvent): FlightEvent? {
        val stamped: FlightEvent
        val accepted: Boolean
        synchronized(offerLock) {
            stamped = event.copy(seq = sequenceStore.next())
            accepted = queue.offer(stamped)
        }
        if (!accepted) {
            droppedTotal.incrementAndGet()
            pendingDrop.incrementAndGet()
            return null
        }
        return stamped
    }

    /** Offers one event: true when accepted, drop counted otherwise. */
    fun offer(event: FlightEvent): Boolean = offerStamped(event) != null

    /** Events dropped because the queue was full (ever, on this instance). */
    fun droppedCount(): Long = droppedTotal.get()

    /** Explicit flush of everything buffered so far (best effort). */
    fun flush() {
        queue.offer(FLUSH_MARKER)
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
        // seq is already stamped by offerStamped under the offer lock; never re-stamp.
        val line = FlightCodec.encodeLine(event)
        emitLine(event, line)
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
        ring.enforceCaps()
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
                val f = currentFile ?: return
                fsync.fsync(f)
            }
            lastFlushMs = clock.nowMs()
        } catch (e: Exception) {
            // the record path never throws
        }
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
