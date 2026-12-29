package org.evensteven.phone.service

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.ChecksSdkIntAtLeast
import java.util.concurrent.atomic.AtomicBoolean

internal fun usesVibratorManager(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.S

@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
internal fun vibratorManagerAvailable(): Boolean = usesVibratorManager(Build.VERSION.SDK_INT)

/**
 * #1477 Shri DECIDED (39857600): the failed/lost headset notice alerts once
 * with tone + vibration; a silent phone vibrates only; clear on recovery is
 * silent. Never switches the call to the loudspeaker: the tone renders on the
 * live call's own stream like the call-waiting beep (#831 precedent,
 * IncomingRingController.startWaitingTone) and no route is touched.
 *
 * Quiet hours and phone sound limits are preserved: a total-silence DND
 * filter (NONE/ALARMS) suppresses everything, exactly like ring alerts.
 */
object HeadsetNoticeAlert {

    private const val TONE_MS = 300
    private const val VIBRATE_MS = 400L
    private const val TONE_VOLUME = 60

    /** Total-silence DND suppresses the notice alert entirely (quiet hours). */
    private fun totalSilence(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val filter = nm?.currentInterruptionFilter
        return filter == NotificationManager.INTERRUPTION_FILTER_NONE ||
            filter == NotificationManager.INTERRUPTION_FILTER_ALARMS
    }

    private fun ringerMode(context: Context): Int =
        (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode
            ?: AudioManager.RINGER_MODE_NORMAL

    /** Plays the one-shot warning: tone unless silent/vibrate-only, vibration unless total silence. */
    fun playWarning(context: Context) {
        if (totalSilence(context)) return
        val mode = ringerMode(context)
        val toneOk = mode == AudioManager.RINGER_MODE_NORMAL
        if (toneOk) playTone(context)
        vibrateOnce(context)
    }

    private fun playTone(context: Context) {
        val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull() ?: return
        val gen = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME) }.getOrNull()
            ?: return
        retainHeadsetAlertTone(
            tone = object : HeadsetAlertTone {
                override fun start(durationMs: Int): Boolean =
                    gen.startTone(ToneGenerator.TONE_PROP_BEEP, durationMs)

                override fun release() = gen.release()
            },
            scheduler = HeadsetAlertToneScheduler { delayMs, task ->
                handler.postDelayed({ task() }, delayMs)
            },
            durationMs = TONE_MS,
        )
    }

    private fun vibrateOnce(context: Context) {
        val vibrator = runCatching {
            if (vibratorManagerAvailable()) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull() ?: return
        if (!vibrator.hasVibrator()) return
        runCatching {
            val effect = VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE)
            val attrs = AudioAttributes.Builder()
                // #1477 silent-phone vibration candidate (WikiSteve 14:19Z): Android 11
                // drops USAGE_NOTIFICATION_RINGTONE vibrations while the ringer is
                // silent, so the failed/lost notice never vibrated there.
                // USAGE_VOICE_COMMUNICATION_SIGNALLING is the candidate; device proof
                // (dumpsys vibrator) decides, PM keeps the blocker decision.
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            vibrator.vibrate(effect, attrs)
        }
    }
}

internal interface HeadsetAlertTone {
    fun start(durationMs: Int): Boolean
    fun release()
}

internal fun interface HeadsetAlertToneScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): Boolean
}

/** Keeps ToneGenerator alive through its requested asynchronous playback duration. */
internal fun retainHeadsetAlertTone(
    tone: HeadsetAlertTone,
    scheduler: HeadsetAlertToneScheduler,
    durationMs: Int,
) {
    val released = AtomicBoolean(false)
    val releaseOnce = {
        if (released.compareAndSet(false, true)) runCatching { tone.release() }
    }
    val started = runCatching { tone.start(durationMs) }.getOrDefault(false)
    if (!started) {
        releaseOnce()
        return
    }
    val scheduled = runCatching { scheduler.schedule(durationMs.toLong(), releaseOnce) }.getOrDefault(false)
    if (!scheduled) releaseOnce()
}
