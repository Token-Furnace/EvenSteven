package org.evensteven.phone.service.moonshine

/**
 * Engine-neutral events of one Moonshine stream, as the native listener
 * reports them (#834).
 *
 * [lineId] is the library's opaque line id: a stable key only - it is NOT
 * monotonic and may be negative. [text] is the line's current text.
 */
sealed interface MoonshineEvent {
    data class LineStarted(val lineId: Long, val text: String) : MoonshineEvent
    data class LineTextChanged(val lineId: Long, val text: String) : MoonshineEvent
    data class LineCompleted(val lineId: Long, val text: String) : MoonshineEvent
    data class Error(val category: String) : MoonshineEvent
}

/**
 * The decoder seam a leg is driven through. The real implementation wraps
 * `ai.moonshine.voice.Transcriber` and one stream handle; the JVM unit tests
 * use a scripted fake. All methods are called on the leg's decoder thread
 * except [setEventListener] (construction time).
 */
interface MoonshineDecoder {
    /**
     * Registers the receiver of line events. Events are delivered
     * synchronously from inside [addAudio] on the calling thread.
     */
    fun setEventListener(listener: (MoonshineEvent) -> Unit)

    /** Throws when the engine cannot open a stream; never returns an error code. */
    fun createStream(): Int
    fun startStream(handle: Int)
    fun stopStream(handle: Int)
    fun freeStream(handle: Int)

    /**
     * Feeds 16 kHz PCM16. Converts to float internally; the sample rate is
     * passed through to the library (it resamples to 16 kHz itself).
     */
    fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int)

    /**
     * True when the underlying model/stream can be opened NOW (#834). The
     * Moonshine model load takes seconds; a decoder thread must keep the
     * backlog instead of blocking on [createStream] or dropping audio.
     * Default true keeps scripted JVM fakes unchanged.
     */
    fun isReady(): Boolean = true

    /**
     * For an engine in another process, where [addAudio] only hands the audio
     * over (#834): waits until everything fed so far is decoded and says what
     * that took. Null when [addAudio] already did the work itself.
     */
    fun awaitDecoded(handle: Int): DecodeTime? = null

    /** [addedSilenceMs]: silence decoded on top, to carry the last words through. */
    class DecodeTime(val wallMs: Long, val addedSilenceMs: Long)
}
