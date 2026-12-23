package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection

/** Deterministic millisecond clock for the backend unit tests. */
class FakeClock(var now: Long = 0L) {
    fun advance(ms: Long) {
        now += ms
    }

    fun read(): Long = now
}

/**
 * Scripted fake decoder (DESIGN-B 9.1: the fake must have real counters and
 * emit text for the phrase it "heard" - booleans cannot assert C/D/F/K).
 */
class FakeMoonshineDecoder(
    private val clock: FakeClock,
    private val direction: PcmTapDirection = PcmTapDirection.NEAR,
) : MoonshineDecoder {

    var listener: ((MoonshineEvent) -> Unit)? = null
    var createCount = 0
    var startCount = 0
    var stopCount = 0
    var freeCount = 0
    var feeds = 0
    var fedSamples = 0L

    /** Controllable model readiness (#834 slow-load tests): false = still loading. */
    var ready: Boolean = true

    var failCreate = false
    var failStart = false

    /** Every call on the first stream fails, as on a handle the library no longer knows. */
    var firstStreamDead = false

    /** Threads that made engine calls. */
    val callers = LinkedHashSet<Thread>()
    var onStop: (FakeMoonshineDecoder) -> Unit = {}

    /** First sample of every fed chunk, in feed order (order-preservation asserts). */
    val fedFirstValues = mutableListOf<Int>()

    override fun isReady(): Boolean = ready

    /** Fake wall cost of one feed; the clock advances by it (RTF driver). */
    var costPerFeedMs: Long = 0L

    /** Called on every feed after the clock advance, to script events. */
    var script: (FakeMoonshineDecoder, ShortArray) -> Unit = { _, _ -> }

    private var nextLineId = 100L

    override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
        this.listener = listener
    }

    override fun createStream(): Int {
        if (failCreate) throw IllegalStateException("create")
        callers += Thread.currentThread()
        createCount++
        return HANDLE + createCount - 1
    }

    override fun startStream(handle: Int) {
        callers += Thread.currentThread()
        startCount++
        if (failStart) throw IllegalStateException("start")
    }

    override fun stopStream(handle: Int) {
        callers += Thread.currentThread()
        stopCount++
        onStop(this)
    }

    override fun freeStream(handle: Int) {
        callers += Thread.currentThread()
        freeCount++
    }

    override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
        feeds++
        fedSamples += pcm16.size
        fedFirstValues.add(pcm16.firstOrNull()?.toInt() ?: Int.MIN_VALUE)
        if (costPerFeedMs > 0) clock.advance(costPerFeedMs)
        callers += Thread.currentThread()
        if (firstStreamDead && handle == HANDLE) throw IllegalStateException("dead stream")
        script(this, pcm16)
    }

    fun emitStarted(text: String, lineId: Long = nextLineId++): Long {
        listener?.invoke(MoonshineEvent.LineStarted(lineId, text))
        return lineId
    }

    fun emitChanged(lineId: Long, text: String) {
        listener?.invoke(MoonshineEvent.LineTextChanged(lineId, text))
    }

    fun emitCompleted(lineId: Long, text: String) {
        listener?.invoke(MoonshineEvent.LineCompleted(lineId, text))
    }

    companion object {
        const val HANDLE = 7
    }
}

/** Records every keyed caption event with its key for replace-by-id assertions. */
class RecordingCaptionSink : CaptionSink {
    data class Partial(val key: CaptionKey, val text: String)
    data class Final(val key: CaptionKey, val text: String)
    data class Gap(val key: CaptionKey, val category: String, val spanMs: Long = 0L)

    val partials = mutableListOf<Partial>()
    val finals = mutableListOf<Final>()
    val gaps = mutableListOf<Gap>()
    val pauses = mutableListOf<Pair<PcmTapDirection, Boolean>>()
    var fallingBehind = 0

    override fun onFallingBehind() {
        fallingBehind++
    }

    override fun onPartial(key: CaptionKey, text: String) {
        partials += Partial(key, text)
    }

    override fun onFinal(key: CaptionKey, text: String) {
        finals += Final(key, text)
    }

    override fun onGap(key: CaptionKey, category: String) {
        gaps += Gap(key, category)
    }

    override fun onGap(key: CaptionKey, category: String, spanMs: Long) {
        gaps += Gap(key, category, spanMs)
    }

    override fun onKeepUpPause(direction: PcmTapDirection, paused: Boolean) {
        pauses += direction to paused
    }

    fun clear() {
        partials.clear()
        finals.clear()
        gaps.clear()
        pauses.clear()
    }
}

/** Builds drained 16 kHz chunks the way the foundation's drain delivers them. */
class ChunkBuilder(private val direction: PcmTapDirection = PcmTapDirection.NEAR) {
    var capturedAtMs = 0L
    var generation = 1L
    var startSeq = 0L

    /**
     * One chunk of [samples] (a 1280-sample / 80 ms block by default) whose
     * capture time and sequence advance by its own audio duration.
     */
    fun chunk(
        amplitude: Int = 10_000,
        samples: Int = 1280,
        silence: Boolean = false,
    ): PcmChunk {
        val pcm = ShortArray(samples) { if (silence) 0.toShort() else amplitude.toShort() }
        val chunk = PcmChunk(
            callKey = "call-1",
            direction = direction,
            generation = generation,
            startSeq = startSeq,
            samples = pcm,
            capturedAtMs = capturedAtMs,
        )
        startSeq += samples
        capturedAtMs += samples * 1000L / 16_000L
        return chunk
    }
}
