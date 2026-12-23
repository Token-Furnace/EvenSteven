package org.evensteven.phone.service

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.service.nemotron.NemotronDecoder
import org.evensteven.phone.service.nemotron.NemotronModelFiles
import org.evensteven.phone.service.nemotron.NemotronModelManifest
import org.evensteven.phone.service.nemotron.NemotronSpeedCheck
import org.evensteven.phone.service.nemotron.NemotronTuning

/** The Nemotron speed check of `-PnemotronSherpaAar` builds (#834, Task A); its stub twin returns null. */
fun nemotronCaptionSpeedCheck(context: Context): CaptionSpeedCheck? =
    NemotronCaptionSpeedCheck(context.applicationContext)

/**
 * Loads the shared Nemotron model once and decodes the bounded bundled
 * speech on both sides, then (when both together are too slow) on the far
 * side alone; see [NemotronSpeedCheck] for the verdicts. The verdict is
 * mapped onto the stored [CaptionSpeed]: FAST_BOTH is FAST, ONE_SIDE_ONLY
 * is SLOW (the one-side slow-phone path), and TOO_SLOW_ONE_SIDE is SLOW with
 * [oneSideTooSlow] set, which demotes the phone to Moonshine. UNKNOWN (no
 * model, cancelled, hot, timeout, error) is never stored.
 *
 * The speech is the same piper en_US-lessac-medium sample as the Moonshine
 * check (MIT; the instrumented tests' audio), played twice per side so
 * each side measures several seconds. It must produce text or the time
 * proves nothing.
 */
private class NemotronCaptionSpeedCheck(private val context: Context) : CaptionSpeedCheck {

    private val heat = PhoneHeat(context)
    private val files = NemotronModelFiles(context.filesDir)

    @Volatile
    private var tooSlowOneSide = false

    override val oneSideTooSlow: Boolean get() = tooSlowOneSide

    override val cacheKey: String?
        get() = runCatching {
            // Null when the sherpa library cannot load here: then run() is UNKNOWN.
            if (!NemotronEngine.libraryLoads()) {
                null
            } else {
                val encoder = NemotronModelManifest.SHA256.getValue(NemotronModelFiles.ENCODER)
                "${NEMOTRON_SPEED_KEY_PREFIX}3-5-asr-streaming-0.6b-1120ms-int8-${encoder.take(12)}/check-$CHECK_VERSION"
            }
        }.getOrNull()

    override fun run(cancelled: () -> Boolean): CaptionSpeed {
        check(Looper.myLooper() != Looper.getMainLooper()) { "speed check on the main thread" }
        tooSlowOneSide = false
        // Before any load, which alone takes seconds. A missing model is
        // never started: UNKNOWN, and the caller tries again when it arrives.
        if (heat.hot() || cancelled() || !files.present()) return CaptionSpeed.UNKNOWN
        val endsAtMs = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val speech = runCatching(::readSpeech).getOrNull() ?: return CaptionSpeed.UNKNOWN

        val lease = NemotronEngineHolder.acquire(files) { Log.i(TAG, it) }
        try {
            val engine = lease.engine
            engine.startLoad()
            while (!engine.loadSettled()) {
                if (cancelled() || SystemClock.elapsedRealtime() >= endsAtMs) {
                    return CaptionSpeed.UNKNOWN
                }
                try {
                    Thread.sleep(LOAD_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return CaptionSpeed.UNKNOWN
                }
            }
            // Settled: awaitLoaded only reads the latch outcome now.
            if (!engine.awaitLoaded()) return CaptionSpeed.UNKNOWN

            val verdict = NemotronSpeedCheck(
                speech = speech,
                decoders = { NemotronDecoder(engine::loadSettled, engine::openStream) },
                config = NemotronTuning.config(),
                nowMs = SystemClock::elapsedRealtime,
                tooHot = heat::hot,
                onSideDone = { engine.decodingEnded() },
                onRunStart = { sides -> repeat(sides) { engine.decodingStarted() } },
            ).run(endsAtMs - SystemClock.elapsedRealtime(), cancelled)
            tooSlowOneSide = verdict == NemotronSpeedCheck.Verdict.TOO_SLOW_ONE_SIDE
            val speed = when (verdict) {
                NemotronSpeedCheck.Verdict.FAST_BOTH -> CaptionSpeed.FAST
                NemotronSpeedCheck.Verdict.ONE_SIDE_ONLY,
                NemotronSpeedCheck.Verdict.TOO_SLOW_ONE_SIDE,
                -> CaptionSpeed.SLOW
                NemotronSpeedCheck.Verdict.UNKNOWN -> CaptionSpeed.UNKNOWN
            }
            Log.i(TAG, "nemotron caption speed check: $verdict")
            return speed
        } finally {
            lease.close()
        }
    }

    private fun readSpeech(): ShortArray {
        val bytes = context.assets.open(SPEECH_ASSET).use { it.readBytes() }
        val once = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(once)
        return once + once
    }

    private companion object {
        const val TAG = "CaptionSpeed"
        const val SPEECH_ASSET = "nemotron-check/speech-16k.pcm"

        /** Raise it when the check itself changes: stored results are then taken again. */
        const val CHECK_VERSION = 1

        /**
         * Model load (the 658 MB encoder takes seconds, far longer on a
         * slow phone) plus both-side and one-side passes; each pass
         * already stops early once it is clearly too slow.
         */
        const val TIMEOUT_MS = 90_000L
        const val LOAD_POLL_MS = 20L
    }
}
