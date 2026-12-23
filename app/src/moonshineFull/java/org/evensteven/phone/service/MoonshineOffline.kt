package org.evensteven.phone.service

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import ai.moonshine.voice.JNI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.evensteven.phone.service.captionmodel.CaptionModelInUse
import org.evensteven.phone.service.captionmodel.CaptionModelStager
import org.evensteven.phone.service.moonshine.MoonshineSpeedCheck
import org.evensteven.phone.service.moonshine.MoonshineWriteUp
import org.evensteven.phone.sip.PcmTapDirection

/** The engine for own sides that were saved during a call (#834); the stub build has none. */
fun nearWriteUpEngine(context: Context): NearWriteUpEngine? = MoonshineWriteUpEngine(context.applicationContext)

/** The speed check of this build's caption engine (#834); the stub build has none. */
fun captionSpeedCheck(context: Context): CaptionSpeedCheck? = MoonshineCaptionSpeedCheck(context.applicationContext)

/** Loads the model for each write-up and frees it afterwards: a call may need the memory. */
private class MoonshineWriteUpEngine(private val context: Context) : NearWriteUpEngine {
    override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult {
        // Lease the model files for the whole load/use/close, so a settings
        // delete cannot unlink them under this engine (#834 review).
        CaptionModelInUse.acquire(CaptionModelPack.MOONSHINE)
        try {
            val native = loadMoonshine(context, NativeMoonshineEngine.LOAD_TIMEOUT_MS, cancelled)
                ?: return if (cancelled()) WriteUpResult.Cancelled else WriteUpResult.Failed("model not loaded")
            native.decoderStarted()
            return try {
                MoonshineWriteUp(NativeMoonshineDecoder({ native }, PcmTapDirection.NEAR)).transcribe(audio, cancelled)
            } finally {
                native.requestClose()
                native.decoderExited()
            }
        } finally {
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
        }
    }
}

/**
 * Bundled input: 2.7 s of synthetic English speech (piper en_US-lessac-medium,
 * MIT; the audio of the instrumented tests), played twice on each side. Real
 * words, so the whole model runs; it does not cover noise or other accents.
 */
private class MoonshineCaptionSpeedCheck(private val context: Context) : CaptionSpeedCheck {
    private val heat = PhoneHeat(context)

    override val cacheKey: String?
        get() = runCatching {
            JNI.ensureLibraryLoaded()
            "moonshine-${JNI.moonshineGetVersion()}/${MoonshineModelManifest.MODEL_VERSION}/check-$CHECK_VERSION"
        }.getOrNull()

    override fun run(cancelled: () -> Boolean): CaptionSpeed {
        check(Looper.myLooper() != Looper.getMainLooper()) { "speed check on the main thread" }
        // Before the model load, which alone takes seconds.
        if (heat.hot() || cancelled()) return CaptionSpeed.UNKNOWN
        val endsAtMs = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val speech = runCatching(::readSpeech).getOrNull() ?: return CaptionSpeed.UNKNOWN
        // Lease the model files until the engine is closed, so a settings
        // delete cannot unlink them under this check (#834 review).
        CaptionModelInUse.acquire(CaptionModelPack.MOONSHINE)
        try {
            val native = loadMoonshine(context, TIMEOUT_MS, cancelled) ?: return CaptionSpeed.UNKNOWN
            // Both sides hold the engine from here, so a side that hangs keeps it alive.
            PcmTapDirection.entries.forEach { _ -> native.decoderStarted() }
            try {
                return MoonshineSpeedCheck(
                    speech = speech,
                    decoders = { direction -> NativeMoonshineDecoder({ native }, direction) },
                    nowMs = SystemClock::elapsedRealtime,
                    tooHot = heat::hot,
                    onSideDone = native::decoderExited,
                ).run(endsAtMs - SystemClock.elapsedRealtime(), cancelled).also { Log.i(TAG, "caption speed check: $it") }
            } finally {
                native.requestClose() // closed by the last side to end
            }
        } finally {
            CaptionModelInUse.release(CaptionModelPack.MOONSHINE)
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
        const val SPEECH_ASSET = "moonshine-check/speech-16k.pcm"

        /** Raise it when the check itself changes: stored results are then taken again. */
        const val CHECK_VERSION = 1

        /** Model load (3-7 s) and at most twice the audio on a phone that is too slow. */
        const val TIMEOUT_MS = 30_000L
    }
}

/** Null when there is no model, it does not load in time, or [cancelled]. The caller closes it. */
private fun loadMoonshine(context: Context, timeoutMs: Long, cancelled: () -> Boolean): NativeMoonshineEngine? {
    if (!NativeMoonshineEngine.libraryProbe()) return null
    val files = MoonshineModelFiles(context)
    if (!files.isStaged() && !files.isBundled()) return null
    val native = NativeMoonshineEngine(files.modelDir)
    native.startLoadAfter {
        val failure = (stageMoonshineModel(files) as? CaptionModelStager.Outcome.Failed)?.reason
        // A call that started during the copy loads the model itself: not twice at once.
        failure ?: if (cancelled()) "cancelled" else null
    }
    val endsAtMs = SystemClock.elapsedRealtime() + timeoutMs
    while (native.transcriberOrNull() == null) {
        if (cancelled() || native.loadFailed() || SystemClock.elapsedRealtime() >= endsAtMs) {
            native.requestClose()
            return null
        }
        try {
            Thread.sleep(LOAD_POLL_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            native.requestClose()
            return null
        }
    }
    return native
}

private val stagingLock = Any()

/** One at a time: a call and a check or write-up must not write the same model files at once. */
internal fun stageMoonshineModel(files: MoonshineModelFiles): CaptionModelStager.Outcome =
    synchronized(stagingLock) { files.stage() }

private const val LOAD_POLL_MS = 20L
