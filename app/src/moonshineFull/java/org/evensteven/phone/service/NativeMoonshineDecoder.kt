package org.evensteven.phone.service

import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.sip.PcmTapDirection

/**
 * One Moonshine stream as a [MoonshineDecoder] (#834): thin adapter over the
 * shared [NativeMoonshineEngine] and this leg's stream handle. Every call
 * happens on the leg's decoder thread (the core's contract), so the handle
 * needs no lock of its own.
 */
internal class NativeMoonshineDecoder(
    private val engine: NativeMoonshineEngine,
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
     * blocking the decoder thread in [createStream].
     */
    override fun isReady(): Boolean = engine.transcriberOrNull() != null

    override fun createStream(): Int {
        val transcriber = engine.awaitLoaded()
            ?: throw IllegalStateException("moonshine model not loaded")
        val created = transcriber.createStream()
        handle = created
        engine.registerStream(created) { event -> listener?.invoke(event) }
        return created
    }

    override fun startStream(handle: Int) {
        engine.transcriberOrNull()?.startStream(handle)
    }

    override fun stopStream(handle: Int) {
        engine.transcriberOrNull()?.stopStream(handle)
    }

    override fun freeStream(handle: Int) {
        engine.transcriberOrNull()?.freeStream(handle)
        engine.unregisterStream(handle)
        if (this.handle == handle) this.handle = -1
    }

    override fun addAudio(handle: Int, pcm16: ShortArray, sampleRateHz: Int) {
        val transcriber = engine.transcriberOrNull() ?: return
        // ShortArray -> float[] happens here on the decoder thread, never on
        // the audio path (DESIGN-B 5). The library resamples to 16 kHz itself;
        // 16 kHz is the no-resample fast path, not a requirement.
        val floats = FloatArray(pcm16.size) { pcm16[it] / 32768.0f }
        transcriber.addAudioToStream(handle, floats, sampleRateHz)
    }
}
