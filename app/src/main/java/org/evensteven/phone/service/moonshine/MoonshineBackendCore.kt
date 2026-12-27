package org.evensteven.phone.service.moonshine

import java.util.concurrent.atomic.AtomicBoolean
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot

/**
 * The pure-JVM heart of the caption backend (#834): one [LegDecoderCore] per
 * direction sharing one keyed caption sink. It was written for the Moonshine
 * engine (removed in #1299) and keeps that name; the NPU engine uses it now.
 *
 * The NPU backend supplies real decoders; the JVM unit tests supply scripted
 * fakes. Nothing here touches Android or an engine library, so the queue, gate,
 * detector, pause machine, coalescing and gap semantics are all testable deterministically.
 */
class MoonshineBackendCore(
    private val sink: CaptionSink,
    decoderFactory: (PcmTapDirection) -> MoonshineDecoder,
    private val config: MoonshineConfig = MoonshineConfig(),
    private val nowMs: () -> Long,
) {

    private val legs: Map<PcmTapDirection, LegDecoderCore> =
        PcmTapDirection.entries.associateWith { direction ->
            LegDecoderCore(
                direction = direction,
                sink = sink,
                decoder = decoderFactory(direction),
                config = config,
                nowMs = nowMs,
                onFallingBehind = ::onLegFallingBehind,
            )
        }

    private val fallingBehindTold = AtomicBoolean(false)

    /** One side alone too slow says nothing about both: only then is the speed judged again. */
    private fun onLegFallingBehind() {
        if (legs.values.all { it.isDecoding() } && fallingBehindTold.compareAndSet(false, true)) {
            sink.onFallingBehind()
        }
    }

    /** Any thread: switches one side off or on, see [LegDecoderCore.setDecoding]. */
    fun setDecoding(direction: PcmTapDirection, on: Boolean) = leg(direction).setDecoding(on)

    fun leg(direction: PcmTapDirection): LegDecoderCore = legs.getValue(direction)

    fun start() {
        legs.values.forEach { it.start() }
    }

    /** Drain thread: copy + enqueue into the matching leg only. */
    fun pushPcm(chunk: PcmChunk) {
        leg(chunk.direction).pushPcm(chunk)
    }

    /** Decoder thread of [direction]: one iteration. */
    fun step(direction: PcmTapDirection): Boolean = leg(direction).step()

    /** See [LegDecoderCore.awaitStartupAudio]. */
    fun awaitStartupAudio() = legs.values.forEach { it.awaitStartupAudio() }

    fun startupAudioDelivered() = legs.values.forEach { it.startupAudioDelivered() }

    fun requestStop() {
        legs.values.forEach { it.requestStop() }
    }

    fun shouldContinue(direction: PcmTapDirection): Boolean = leg(direction).shouldContinue()

    /** Both legs' call-to-date RTF, each null when that leg measured nothing. */
    fun rtfSnapshot(): RtfSnapshot = RtfSnapshot(
        near = leg(PcmTapDirection.NEAR).rtfSnapshot(),
        far = leg(PcmTapDirection.FAR).rtfSnapshot(),
    )

    /** Decoder thread of [direction]: flush and release the stream. */
    fun finish(direction: PcmTapDirection) = leg(direction).finishOnDecoderThread()
}
