package org.evensteven.phone.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.app.NotificationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telecom.TelecomManager
import android.util.Log
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.ring.InterruptionFilter
import org.evensteven.phone.ring.ResolvedTone
import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.ring.RingDecision
import org.evensteven.phone.ring.RingEnvironment
import org.evensteven.phone.ring.RingMode
import org.evensteven.phone.ring.RingPolicy
import org.evensteven.phone.ring.RingTone
import org.evensteven.phone.ring.RingTransport
import org.evensteven.phone.ring.RingerMode
import org.evensteven.phone.ring.VibrationReassert
import java.io.File

/**
 * Owns incoming-call ringing for both transports (#844): resolves the
 * per-account policy, plays the tone looped and/or vibrates, and stops on
 * answer/decline/end.
 *
 * This replaces the notification-channel sound for SIP calls (#843) and
 * silences Telecom's SIM ringtone before taking over when a SIM account has a
 * non-default policy. One owner token at a time: a new incoming call stops the
 * previous alert, so the two transports can never ring over each other.
 *
 * All methods run on the main thread (Telecom/coordinator callbacks) and are
 * synchronized defensively.
 */
class IncomingRingController(
    context: Context,
    private val repository: RingSettingsRepository,
) {
    private val appContext = context.applicationContext
    private val telecomManager =
        appContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var owner: String? = null
    private var accountKey: String? = null

    // #844 vibration re-assert (see armVibration): scheduled ticks and the
    // state they must re-check before touching the vibrator again.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vibrationTasks = ArrayList<Runnable>()
    private var vibrationToken: String? = null
    private var vibrationWanted = false

    // #844: the last owner silenced by the user/platform. Latched so a later
    // snapshot emission for the same still-ringing call cannot re-arm the tone.
    private var silencedOwner: String? = null

    // #844 lab hook (see setLabWavRingEngineActive): while true the lab WAV
    // ring engine owns the ring and this controller starts nothing.
    private var labWavRingEngineActive = false

    /**
     * Starts (or keeps) ringing for [callOwner]. Idempotent for the same
     * owner; a different owner replaces the previous alert.
     *
     * For a SIM with a non-default policy Telecom's own ringtone is silenced
     * first (it may already have started - see the race note below). If the
     * silence request is refused we still run the vibrator but skip our tone:
     * two ringtones at once is worse than the platform's one.
     */
    @Synchronized
    fun start(
        callOwner: String,
        transport: RingTransport,
        ringAccountKey: String,
        lineLabel: String,
        screeningTone: Boolean = false,
    ) {
        if (owner == callOwner && accountKey == ringAccountKey) return
        stopLocked()

        // Latched silence or the lab WAV engine owning the ring: keep the owner
        // token (so a later stop callback is exact) but start no tone, no
        // vibration and ask Telecom to silence nothing.
        val suppression = when {
            labWavRingEngineActive -> "lab_wav_engine"
            callOwner == silencedOwner -> "silenced"
            else -> null
        }
        if (suppression != null) {
            owner = callOwner
            accountKey = ringAccountKey
            Log.i(
                TAG,
                "ring_suppressed reason=$suppression account=$ringAccountKey " +
                    "transport=$transport label=$lineLabel"
            )
            return
        }

        val lineSettings = repository.get(ringAccountKey)
        val settings = if (screeningTone) {
            RingPolicy.withScreeningTone(
                lineSettings, repository.get(RingAccountKeys.SCREENING), readEnvironment().ringerMode
            )
        } else {
            lineSettings
        }
        val environment = readEnvironment()
        val systemDefaultUri = runCatching {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.toString()
        }.getOrNull()
        val customFileExists = (settings.tone as? RingTone.Custom)?.let { tone ->
            File(tone.path).let { it.exists() && it.canRead() }
        } ?: true
        val decision = RingPolicy.resolve(settings, environment, systemDefaultUri, customFileExists)

        // SIM in the pure default state: Telecom already rings with the system
        // ringtone and vibrates per system settings. Do nothing extra.
        if (transport == RingTransport.CELLULAR && settings.isSystemDefault) {
            owner = callOwner
            accountKey = ringAccountKey
            Log.i(
                TAG,
                "ring_decision account=$ringAccountKey transport=$transport label=$lineLabel " +
                    "mode=PLATFORM tone=platform vibrate=platform fallback=false " +
                    "ringer=${environment.ringerMode} dnd=${environment.interruptionFilter} " +
                    "platform_silenced=n/a tone_started=false"
            )
            return
        }

        // SIM: Telecom rings the system ringtone. For anything but the pure
        // default policy ask it to silence, as early as this callback allows.
        // Race: Telecom may have started the ringtone before InCallService is
        // bound, so a brief system ring is possible before it stops - we
        // cannot remove that window from a dialer, only shrink it.
        var platformSilenced = true
        if (transport == RingTransport.CELLULAR && RingPolicy.needsPlatformSilencing(settings)) {
            platformSilenced = silencePlatformRinger()
        }

        owner = callOwner
        accountKey = ringAccountKey

        val wantsTone = decision.tone != null &&
            (transport == RingTransport.SIP || platformSilenced)
        val toneStarted = if (wantsTone) startTone(decision.tone!!) else false
        if (decision.vibrate) armVibration(callOwner)

        Log.i(
            TAG,
            "ring_decision account=$ringAccountKey transport=$transport label=$lineLabel " +
                "mode=${decision.mode} tone=${toneToken(decision)} vibrate=${decision.vibrate} " +
                "fallback=${decision.fallbackToDefault} ringer=${environment.ringerMode} " +
                "dnd=${environment.interruptionFilter} platform_silenced=$platformSilenced " +
                "tone_started=$toneStarted"
        )
        if (decision.mode == RingMode.SILENT && !decision.hasAlert) {
            Log.i(TAG, "ring_silent account=$ringAccountKey transport=$transport")
        }
    }

    /**
     * Stops ringing. With a non-null [callOwner] only that owner is stopped, so
     * a stale end callback for an old call can never kill a newer alert.
     */
    @Synchronized
    fun stop(callOwner: String? = null) {
        if (callOwner != null && callOwner != owner) return
        stopLocked()
    }

    /**
     * #844: the user or the platform asked for silence. Stops the alert and
     * latches the owner so a later snapshot emission for the same ringing call
     * cannot start it again. With a non-null [callOwner] only that owner is
     * affected, so a stale silence callback can never kill a newer alert.
     */
    @Synchronized
    fun silence(callOwner: String? = null) {
        if (callOwner != null && callOwner != owner) return
        val current = owner ?: return
        silencedOwner = current
        stopLocked()
    }

    /**
     * #844 lab hook for the WAV ring engine: while [active] this controller
     * starts no tone, no vibration and requests no platform-ringer silencing -
     * the lab engine is the single ring owner in its `use_files` mode. Turning
     * it on also stops an alert already playing. Wired by the integrator to the
     * engine; every other caller leaves it false.
     */
    @Synchronized
    fun setLabWavRingEngineActive(active: Boolean) {
        if (labWavRingEngineActive == active) return
        labWavRingEngineActive = active
        if (active) stopLocked()
        Log.i(TAG, "ring_lab_wav_engine active=$active")
    }

    /** True while the lab WAV ring engine owns incoming ringing (#844). */
    @Synchronized
    fun isLabWavRingEngineActive(): Boolean = labWavRingEngineActive

    /** Call screening silenced a SIM call after Android had been told to ring. Best effort. */
    @Synchronized
    fun silencePlatformForScreening() {
        silencePlatformRinger()
    }

    /** True while this owner is the active ring. Used by tests/diagnostics. */
    @Synchronized
    fun isRingingFor(callOwner: String): Boolean = owner == callOwner && (mediaPlayer != null || vibrator != null)

    private fun stopLocked() {
        val stoppedOwner = owner
        val stoppedAccount = accountKey
        cancelVibrationTasks()
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        owner = null
        accountKey = null
        if (stoppedOwner != null) {
            Log.i(TAG, "ring_stopped owner=$stoppedOwner account=$stoppedAccount")
        }
    }

    /**
     * #844: plays [tone] and, when it cannot be played, falls back to the
     * system default ringtone instead of going silent - the platform ringer
     * may already have been silenced for a SIM, and a call must never become
     * mute because one URI is unplayable. Returns whether something plays.
     */
    private fun startTone(tone: ResolvedTone): Boolean {
        if (playTone(tone)) return true
        val fallback = runCatching {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.toString()
        }.getOrNull()?.let { ResolvedTone.UriTone(it) }
        if (fallback != null && fallback != tone && playTone(fallback)) {
            Log.i(TAG, "ring_tone_fallback to=system-default")
            return true
        }
        Log.w(TAG, "ring_tone_failed no playable tone")
        return false
    }

    private fun playTone(tone: ResolvedTone): Boolean = runCatching {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        // Ring volume is the system's: never call setVolume here.
        mediaPlayer = MediaPlayer().apply {
            setAudioAttributes(attrs)
            when (tone) {
                is ResolvedTone.FileTone -> setDataSource(tone.path)
                is ResolvedTone.UriTone -> setDataSource(appContext, Uri.parse(tone.uri))
            }
            isLooping = true
            prepare()
            start()
        }
        true
    }.getOrElse {
        Log.w(TAG, "ring_tone_failed category=${it.javaClass.simpleName}")
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        false
    }

    /**
     * #844: arms the vibrate waveform for [callOwner] and keeps it alive.
     *
     * The SIP stack cancels the app's vibration while processing the same
     * INVITE (S20 evidence: start before our decision, `Canceling vibration`
     * ~10 ms later - not our stopLocked, which only logs at call end). The
     * first start therefore waits out that window, and ticks at +1.2 s/+2.5 s
     * restart the (repeating) waveform if something cancelled it. Each tick
     * re-checks the owner token, the silence latch, the lab WAV hook and the
     * policy, so a silenced call can never re-vibrate.
     */
    private fun armVibration(callOwner: String) {
        cancelVibrationTasks()
        vibrationToken = callOwner
        vibrationWanted = true
        VibrationReassert.DELAYS_MS.forEachIndexed { index, delay ->
            val task = Runnable { onVibrationTick(callOwner, first = index == 0) }
            vibrationTasks += task
            mainHandler.postDelayed(task, delay)
        }
    }

    private fun onVibrationTick(callOwner: String, first: Boolean) {
        if (!VibrationReassert.canVibrate(
                scheduledOwner = callOwner,
                owner = owner,
                silencedOwner = silencedOwner,
                labWavRingEngineActive = labWavRingEngineActive,
                policyWantsVibration = vibrationWanted,
            )
        ) return
        startVibration()
        Log.i(
            TAG,
            (if (first) "ring_vibrate_start" else "ring_vibrate_reassert") + " owner=$callOwner"
        )
    }

    private fun cancelVibrationTasks() {
        vibrationTasks.forEach(mainHandler::removeCallbacks)
        vibrationTasks.clear()
        vibrationToken = null
        vibrationWanted = false
    }

    private fun startVibration() {
        val v = vibrator() ?: return
        if (!v.hasVibrator()) return
        runCatching {
            val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN, VIBRATION_REPEAT_FROM)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            v.vibrate(effect, attrs)
            vibrator = v
        }.onFailure {
            Log.w(TAG, "ring_vibrate_failed category=${it.javaClass.simpleName}")
        }
    }

    private fun vibrator(): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun readEnvironment(): RingEnvironment {
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val notifications = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val ringerMode = when (audio?.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            else -> RingerMode.NORMAL
        }
        val filter = when (notifications?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> InterruptionFilter.PRIORITY
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> InterruptionFilter.ALARMS
            NotificationManager.INTERRUPTION_FILTER_NONE -> InterruptionFilter.NONE
            else -> InterruptionFilter.ALL
        }
        return RingEnvironment(
            ringerMode = ringerMode,
            interruptionFilter = filter,
            vibratorAvailable = runCatching { vibrator()?.hasVibrator() == true }.getOrDefault(true),
        )
    }

    /**
     * Asks Telecom to stop the SIM ringtone. The default dialer is allowed to
     * call this even though the public API is annotated MODIFY_PHONE_STATE
     * (TelecomServiceImpl uses enforcePermissionOrPrivilegedDialer); a
     * non-default dialer gets a SecurityException, which we report rather
     * than crash. Returns whether the request was accepted.
     *
     * MODIFY_PHONE_STATE is not requested in the manifest on purpose: the
     * default-dialer role is what grants this at runtime, and the call is
     * wrapped so a refusal cannot crash. Lint cannot see the role check.
     */
    @SuppressLint("MissingPermission")
    private fun silencePlatformRinger(): Boolean {
        val tm = telecomManager ?: return false
        val result = runCatching { tm.silenceRinger() }
        return result.fold(
            onSuccess = {
                Log.i(TAG, "ring_platform_silence result=ok")
                true
            },
            onFailure = {
                Log.w(TAG, "ring_platform_silence result=refused category=${it.javaClass.simpleName}")
                false
            }
        )
    }

    private fun toneToken(decision: RingDecision): String = when (val tone = decision.tone) {
        null -> "none"
        is ResolvedTone.FileTone -> "file:${File(tone.path).name}"
        is ResolvedTone.UriTone -> tone.uri.substringBefore('?')
    }

    companion object {
        private const val TAG = "EvenStevenRing"

        // Ring cadence: ~1 s vibrate, ~1 s pause, repeating.
        private val VIBRATION_PATTERN = longArrayOf(0, 1000, 1000)
        private const val VIBRATION_REPEAT_FROM = 0
    }
}
