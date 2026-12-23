package org.evensteven.phone.service.nemotron

import java.util.concurrent.TimeUnit
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.service.moonshine.MoonshineConfig
import org.evensteven.phone.service.moonshine.MoonshineDecoder
import org.evensteven.phone.service.moonshine.MoonshineSpeedCheck
import org.evensteven.phone.sip.PcmTapDirection

/**
 * Nemotron's bounded on-device speed verdict (#834, Task A).
 *
 * Decodes the same known speech on both sides at once (the measurement
 * machinery is Moonshine's [MoonshineSpeedCheck], driven through
 * [NemotronDecoder]s, which are `MoonshineDecoder`s) and judges the
 * COMBINED load: near RTF + far RTF must stay under
 * [MoonshineConfig.rtfClear] (0.7) while both sides decode together.
 * That is stricter than Moonshine's per-side limit on purpose: one
 * sherpa-onnx model with a shared thread pool serves both streams, so the
 * sum is the processor load a real call puts on the phone.
 *
 * When both sides together are too slow, one more bounded pass decodes
 * only the far side (the side that stays live on the slow-phone path):
 * under the limit it is [Verdict.ONE_SIDE_ONLY], over it the phone cannot
 * caption even one side with Nemotron ([Verdict.TOO_SLOW_ONE_SIDE]) and
 * the caller falls back to Moonshine. UNKNOWN covers cancellation, heat,
 * timeout, errors and input that produced no text, exactly as in
 * [MoonshineSpeedCheck]: it proves nothing and is never stored.
 *
 * [onRunStart] fires once per pass with its side count, so the caller can
 * balance its decoder refcounts before either pass starts; [onSideDone]
 * fires on each side's thread after its last engine call.
 */
class NemotronSpeedCheck(
    private val speech: ShortArray,
    private val decoders: (PcmTapDirection) -> MoonshineDecoder,
    private val config: MoonshineConfig = NemotronTuning.config(),
    private val nowMs: () -> Long,
    private val tooHot: () -> Boolean = { false },
    private val onSideDone: () -> Unit = {},
    private val onRunStart: (sides: Int) -> Unit = {},
) {

    enum class Verdict {
        /** Both sides together under the combined limit. */
        FAST_BOTH,

        /** Both together too slow, far side alone under the limit. */
        ONE_SIDE_ONLY,

        /** Even the far side alone is over the limit: fall back to Moonshine. */
        TOO_SLOW_ONE_SIDE,

        /** Nothing measured: cancelled, hot, timeout, error, or no text. */
        UNKNOWN,
    }

    fun run(timeoutMs: Long, cancelled: () -> Boolean): Verdict {
        if (timeoutMs <= 0L || tooHot() || cancelled()) return Verdict.UNKNOWN
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remainingMs(): Long =
            TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())

        onRunStart(PcmTapDirection.entries.size)
        val both = MoonshineSpeedCheck(
            speech = speech,
            decoders = decoders,
            config = config,
            nowMs = nowMs,
            tooHot = tooHot,
            onSideDone = onSideDone,
        )
        // UNKNOWN already covers cancelled/hot/timeout/no-text/error.
        if (both.run(remainingMs(), cancelled) == CaptionSpeed.UNKNOWN) return Verdict.UNKNOWN

        val snapshots = both.lastSnapshots
        val combinedOk = snapshots.size == PcmTapDirection.entries.size &&
            snapshots.all { it != null && it.audioSec >= MIN_AUDIO_SEC } &&
            snapshots.sumOf { it!!.rtf } < config.rtfClear
        if (combinedOk) return Verdict.FAST_BOTH

        if (cancelled() || tooHot() || remainingMs() <= 0L) return Verdict.UNKNOWN
        onRunStart(1)
        val oneSide = MoonshineSpeedCheck(
            speech = speech,
            decoders = decoders,
            config = config,
            nowMs = nowMs,
            tooHot = tooHot,
            onSideDone = onSideDone,
            directions = listOf(PcmTapDirection.FAR),
        )
        return when (oneSide.run(remainingMs(), cancelled)) {
            CaptionSpeed.FAST -> Verdict.ONE_SIDE_ONLY
            CaptionSpeed.SLOW -> Verdict.TOO_SLOW_ONE_SIDE
            CaptionSpeed.UNKNOWN -> Verdict.UNKNOWN
        }
    }

    private companion object {
        /** Less measured audio than this per side is no evidence (mirrors MoonshineSpeedCheck). */
        const val MIN_AUDIO_SEC = 1.0
    }
}
