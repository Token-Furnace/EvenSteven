package org.evensteven.phone.sip

/**
 * Keyed caption output contract (#834, DESIGN-B 5).
 *
 * Engines emit caption events keyed by [CaptionKey]; the coordinator's
 * CaptionStore converts them into the UI/storage model and drops stale ones.
 * This is deliberately separate from [TranscriptionListener]: the keyed sink is
 * what product engines emit into, the listener stays the spike-compatible
 * adapter shape.
 */
data class CaptionKey(
    /** Bumped per call epoch on connect, rebind, redial and call end. */
    val callGeneration: Long,
    val direction: PcmTapDirection,
    /**
     * Engine-owned opaque utterance id (Moonshine line id: stable key only,
     * not monotonic, may be negative). The store maps it to its own monotonic
     * per-direction utterance id.
     */
    val engineUtteranceId: Long,
    /** Partial revision; a final is terminal for the utterance. */
    val revision: Int,
    /** Capture timestamp of the utterance start (orders finals and UI merge). */
    val capturedAtMs: Long,
)

/**
 * Keyed caption sink implemented by the coordinator side. Implementations must
 * keep transcript text out of logs.
 */
interface CaptionSink {
    /** Replace-in-place per (generation, direction, utteranceId). */
    fun onPartial(key: CaptionKey, text: String)

    /** Terminal for the utterance; later partials for it are dropped. */
    fun onFinal(key: CaptionKey, text: String)

    /** Category-only discontinuity marker; the UI shows `[gap]`. */
    fun onGap(key: CaptionKey, category: String)

    /** The same for a loss of known length: [spanMs] of audio from the capture time of [key]. */
    fun onGap(key: CaptionKey, category: String, spanMs: Long) = onGap(key, category)

    /**
     * The decoder of [direction] stopped decoding because the phone cannot keep
     * up ([paused] true), or decodes again (false). The other side is not
     * affected. It is decoder state, not a caption, so it has no generation.
     */
    fun onKeepUpPause(direction: PcmTapDirection, paused: Boolean) {}

    /**
     * Captioning both sides at once is too slow for this phone. At most once
     * per call, only while both sides are being decoded, never for an engine
     * error. On a decoder thread; the receiver judges the speed again.
     */
    fun onFallingBehind() {}
}
