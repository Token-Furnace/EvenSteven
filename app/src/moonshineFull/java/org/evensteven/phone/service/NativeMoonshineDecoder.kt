package org.evensteven.phone.service

import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.sip.PcmTapDirection

/**
 * One Moonshine stream as a [MoonshineDecoder] (#834): thin adapter over the
 * shared [NativeMoonshineEngine] and this leg's stream handle. Every call
 * happens on the leg's decoder thread (the core's contract), so the handle
 * needs no lock of its own. [engine] is a provider (#834, Task A) so building
 * a decoder never leases the shared model by itself.
 */
internal class NativeMoonshineDecoder(
    private val engine: () -> NativeMoonshineEngine,
    private val direction: PcmTapDirection,
) : MoonshineDecoder {

    private var listener: ((MoonshineEvent) -> Unit)? = null
    private var handle: Int = -1

    override fun setEventListener(listener: (MoonshineEvent) -> Unit) {
        this.listener = listener
    }

    /**
     * Non-blocking readiness (#834): the shared model may still be loading;
     * the leg keeps its pre-roll backlog until it is loaded instead of
     * blocking the decoder thread in [createStream]. After a failed load it is
     * "ready" to fail there: the leg then marks the loss instead of waiting
     * without a word until the call ends.
     */
    override fun isReady(): Boolean = engine().transcriberOrNull() != null || engine().loadFailed()

    override fun createStream(): Int {
        val transcriber = engine().awaitLoaded()
            ?: throw IllegalStateException("moonshine model not loaded")
        val created = transcriber.createStream()
        // The library returns its negative error codes here instead of throwing.
        check(created >= 0) { "moonshine stream not created: $created" }
        handle = created
        engine().registerStream(created) { event -> listener?.invoke(event) }
        return created
    }

    override fun startStream(handle: Int) {
        loaded().startStream(handle)
    }

    /** Audio given to a closed engine is lost: that is a failure, not a fast call. */
    private fun loaded() = checkNotNull(engine().transcriberOrNull()) { "moonshine engine closed" }

    override fun stopStream(handle: Int) {
        engine().transcriberOrNull()?.stopStream(handle)
    }

    override fun freeStream(handle: Int) {
        engine().transcriberOrNull()?.freeStream(handle)
        engine().unregisterStream(handle)
        if (this.handle == handle) this.handle = -1
    }

    override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
        val transcriber = loaded()
        // ShortArray -> float[] happens here on the decoder thread, never on
        // the audio path (DESIGN-B 5). The library resamples to 16 kHz itself;
        // 16 kHz is the no-resample fast path, not a requirement.
        val floats = FloatArray(pcm16.size) { pcm16[it] / 32768.0f }
        transcriber.addAudioToStream(handle, floats, sampleRateHz)
    }
}
