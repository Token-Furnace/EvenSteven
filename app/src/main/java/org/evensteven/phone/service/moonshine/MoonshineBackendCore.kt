package org.evensteven.phone.service.moonshine

import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.RtfSnapshot

/**
 * The pure-JVM heart of the Moonshine caption backend (#834): one
 * [LegDecoderCore] per direction sharing one keyed caption sink.
 *
 * The native wrapper (in the `-PmoonshineEngine` source tree) supplies real
 * decoders; the JVM unit tests supply scripted fakes. Nothing here touches
 * Android or the Moonshine AAR, so the queue, gate, detector, pause machine,
 * coalescing and gap semantics are all testable deterministically.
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
            )
        }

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
