package org.evensteven.phone.service.mlkit

import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** In-memory [LegPipe]: the write end appends bytes the read end exposes. */
class FakeLegPipe(
    private val gate: CountDownLatch? = null,
    private val failWrites: Boolean = false,
) : LegPipe {
    val buffer = ByteArrayOutputStream()
    val state = FakePipeState()
    override val readEnd: LegPipeReadEnd = FakeReadEnd(buffer, state)
    override val writeEnd: LegPipeWriteEnd = FakeWriteEnd(buffer, state, gate, failWrites)
}

/** Shared read-end liveness: a closed read end makes writes fail like a real pipe. */
class FakePipeState {
    val readClosed = AtomicBoolean(false)
}

class FakeReadEnd(
    val buffer: ByteArrayOutputStream,
    private val state: FakePipeState = FakePipeState(),
) : LegPipeReadEnd {
    fun close() {
        state.readClosed.set(true)
    }
}

class FakeWriteEnd(
    private val buffer: ByteArrayOutputStream,
    private val state: FakePipeState,
    private val gate: CountDownLatch?,
    private val failWrites: Boolean,
) : LegPipeWriteEnd {
    private val closed = AtomicBoolean(false)
    private val closeCount = java.util.concurrent.atomic.AtomicInteger(0)

    override fun write(bytes: ByteArray): Int {
        gate?.await()
        if (failWrites || state.readClosed.get()) return -1
        synchronized(buffer) { buffer.write(bytes) }
        return bytes.size
    }

    override fun close() {
        closeCount.incrementAndGet()
        closed.set(true)
    }

    override fun isClosed(): Boolean = closed.get()

    fun closeCount(): Int = closeCount.get()
}

class FakeLegPipeFactory(
    private val gate: CountDownLatch? = null,
    private val failFirstPipes: Int = 0,
) : LegPipeFactory {
    val pipes = CopyOnWriteArrayList<FakeLegPipe>()
    override fun create(): LegPipe {
        val fail = pipes.size < failFirstPipes
        val pipe = FakeLegPipe(gate, failWrites = fail)
        pipes += pipe
        return pipe
    }
}

class FakeRecognitionSession(
    val readEnd: LegPipeReadEnd,
    private val onEvent: (RecognitionEvent) -> Unit,
    private val onFlowEnded: () -> Unit,
) : RecognitionSession {
    val stopped = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val closeCount = java.util.concurrent.atomic.AtomicInteger(0)

    override fun stop() {
        stopped.set(true)
    }

    override fun close() {
        closeCount.incrementAndGet()
        if (closed.compareAndSet(false, true)) {
            // The session owns the read end: closing it is closing the pipe.
            (readEnd as? FakeReadEnd)?.close()
        }
    }

    fun emit(event: RecognitionEvent) = onEvent(event)

    fun endFlow() = onFlowEnded()
}

class FakeRecognitionSessionFactory : RecognitionSessionFactory {
    val sessions = CopyOnWriteArrayList<FakeRecognitionSession>()

    /** Runs inside start(), on the caller thread - a session that errors immediately. */
    var onSession: ((FakeRecognitionSession) -> Unit)? = null

    override fun start(
        readEnd: LegPipeReadEnd,
        onEvent: (RecognitionEvent) -> Unit,
        onFlowEnded: () -> Unit,
    ): RecognitionSession =
        FakeRecognitionSession(readEnd, onEvent, onFlowEnded).also {
            sessions += it
            onSession?.invoke(it)
        }
}

class RecordingCaptionSink : CaptionSink {
    data class Event(val kind: Kind, val key: CaptionKey, val text: String)

    enum class Kind { PARTIAL, FINAL, GAP }

    val events = CopyOnWriteArrayList<Event>()

    override fun onPartial(key: CaptionKey, text: String) {
        events += Event(Kind.PARTIAL, key, text)
    }

    override fun onFinal(key: CaptionKey, text: String) {
        events += Event(Kind.FINAL, key, text)
    }

    override fun onGap(key: CaptionKey, category: String) {
        events += Event(Kind.GAP, key, category)
    }

    fun of(kind: Kind): List<Event> = events.filter { it.kind == kind }
}

class RecordingTranscriptionListener : TranscriptionListener {
    val unavailable = CopyOnWriteArrayList<UnavailableReason>()
    val gaps = CopyOnWriteArrayList<String>()

    override fun onPartial(
        backend: TranscriptionBackendId,
        direction: PcmTapDirection,
        text: String,
    ) = Unit

    override fun onFinal(
        backend: TranscriptionBackendId,
        direction: PcmTapDirection,
        text: String,
    ) = Unit

    override fun onUnavailable(reason: UnavailableReason) {
        unavailable += reason
    }

    override fun onGap(
        backend: TranscriptionBackendId,
        direction: PcmTapDirection,
        category: String,
    ) {
        gaps += category
    }
}

/** Polls [condition] without a fixed sleep schedule; fails the test on timeout. */
fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(2)
    }
    check(condition()) { "condition not reached within $timeoutMs ms" }
}
