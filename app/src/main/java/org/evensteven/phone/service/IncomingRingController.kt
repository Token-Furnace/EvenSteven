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
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.telecom.TelecomManager
import android.util.Log
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.ring.AccountRingSettings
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
import org.evensteven.phone.ring.RingingCall
import org.evensteven.phone.ring.RingingCalls
import org.evensteven.phone.ring.VibrationReassert
import java.io.File

/**
 * Owns incoming-call ringing for both transports (#844): resolves the
 * per-account policy, plays the tone looped and/or vibrates, and stops on
 * answer/decline/end.
 *
 * This replaces the notification-channel sound for SIP calls (#843) and
 * silences Telecom's SIM ringtone before taking over when a SIM account has a
 * non-default policy. Only one alert plays at a time, so the two transports can
 * never ring over each other. Calls that ring together are kept in
 * [RingingCalls]: when the one that is heard ends, the other rings again.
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
    private val ringing = RingingCalls()

    /** The call whose alert was started; null while nothing plays. */
    private var playing: RingingCall? = null

    /** Until then a silence request from Telecom is the echo of our own. */
    private var ignoreSilenceUntilMs = 0L

    // #844 vibration re-assert (see armVibration): scheduled ticks and the
    // state they must re-check before touching the vibrator again.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vibrationTasks = ArrayList<Runnable>()
    private var vibrationToken: String? = null
    private var vibrationWanted = false

    // #844 lab hook (see setLabWavRingEngineActive): while true the lab WAV
    // ring engine owns the ring and this controller starts nothing.
    private var labWavRingEngineActive = false

    /**
     * Starts (or keeps) ringing for [callOwner]. Idempotent for the same owner.
     * Another call of the same transport is replaced; one of the other transport
     * waits and rings again when this one ends.
     *
     * A SIM with the default policy that rings alone is left to Telecom. In every
     * other case Telecom's own ringtone is silenced first (it may already have
     * started - see the race note below). If the silence request is refused we
     * still run the vibrator but skip our tone: two ringtones at once is worse
     * than the platform's one.
     *
     * A [quiet] call, silenced by call screening, makes no sound but still counts
     * as ringing: Telecom does not ring for a SIM call that joins it.
     */
    @Synchronized
    fun start(
        callOwner: String,
        transport: RingTransport,
        ringAccountKey: String,
        lineLabel: String,
        screeningTone: Boolean = false,
        quiet: Boolean = false,
    ) {
        if (ringing.find(callOwner, ringAccountKey)?.quiet == quiet) return
        val settings = settingsFor(ringAccountKey, screeningTone)
        val alone = !ringing.anotherRings(transport)
        val rungByTelecom = transport == RingTransport.CELLULAR && settings.isSystemDefault && alone
        val call = RingingCall(
            owner = callOwner,
            transport = transport,
            accountKey = ringAccountKey,
            lineLabel = lineLabel,
            hasAlert = !quiet && (rungByTelecom || decide(settings).hasAlert),
            rungByTelecom = rungByTelecom,
            screeningTone = screeningTone,
            quiet = quiet,
        )
        ringing.add(call)
        // The lab engine owns the ring: keep the owner token (so a later stop
        // callback is exact) but start nothing and ask Telecom nothing.
        val suppression = when {
            labWavRingEngineActive -> "lab_wav_engine"
            ringing.isSilenced(callOwner) -> "silenced"
            else -> null
        }
        if (suppression != null) {
            Log.i(
                TAG,
                "ring_suppressed reason=$suppression account=$ringAccountKey " +
                    "transport=$transport label=$lineLabel"
            )
        }
        // SIM: Telecom rings the system ringtone. For anything but the pure
        // default policy ask it to silence, as early as this callback allows.
        // Race: Telecom may have started the ringtone before InCallService is
        // bound, so a brief system ring is possible before it stops - we
        // cannot remove that window from a dialer, only shrink it.
        val replacesTelecom = transport == RingTransport.CELLULAR && !rungByTelecom ||
            ringing.rungByTelecom && ringing.heard?.rungByTelecom == false
        if (suppression == null && replacesTelecom) {
            platformSilenced = silencePlatformRinger()
            if (platformSilenced) ringing.takeOverFromTelecom()
        }
        playHeard()
    }

    /** Whether Telecom accepted our last request to keep quiet. */
    private var platformSilenced = true

    private fun settingsFor(accountKey: String, screeningTone: Boolean): AccountRingSettings {
        val line = repository.get(accountKey)
        return if (screeningTone) {
            RingPolicy.withScreeningTone(line, repository.get(RingAccountKeys.SCREENING), readEnvironment().ringerMode)
        } else {
            line
        }
    }

    private fun decide(settings: AccountRingSettings): RingDecision {
        val systemDefaultUri = runCatching {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.toString()
        }.getOrNull()
        val customFileExists = (settings.tone as? RingTone.Custom)?.let { tone ->
            File(tone.path).let { it.exists() && it.canRead() }
        } ?: true
        return RingPolicy.resolve(settings, readEnvironment(), systemDefaultUri, customFileExists)
    }

    /** Makes the alert that plays the one of [RingingCalls.heard]. */
    private fun playHeard() {
        val call = if (labWavRingEngineActive) null else ringing.heard
        if (call == playing) return
        stopPlayback()
        if (ringing.isEmpty()) platformSilenced = true
        if (call == null) return
        playing = call
        if (call.rungByTelecom) {
            Log.i(
                TAG,
                "ring_decision account=${call.accountKey} transport=${call.transport} label=${call.lineLabel} " +
                    "mode=PLATFORM tone=platform vibrate=platform fallback=false " +
                    "platform_silenced=n/a tone_started=false"
            )
            return
        }
        val decision = decide(settingsFor(call.accountKey, call.screeningTone))
        val toneStarted = decision.tone != null && platformSilenced && startTone(decision.tone)
        if (decision.vibrate) armVibration(call.owner)
        Log.i(
            TAG,
            "ring_decision account=${call.accountKey} transport=${call.transport} label=${call.lineLabel} " +
                "mode=${decision.mode} tone=${toneToken(decision)} vibrate=${decision.vibrate} " +
                "fallback=${decision.fallbackToDefault} platform_silenced=$platformSilenced " +
                "tone_started=$toneStarted"
        )
    }

    /**
     * Stops ringing. With a non-null [callOwner] only that owner is stopped, so
     * a stale end callback for an old call can never kill a newer alert. Another
     * call that still rings is heard again, unless this one was [answered]: a
     * ringtone must not start in the middle of a conversation.
     */
    @Synchronized
    fun stop(callOwner: String? = null, answered: Boolean = false) {
        if (callOwner == null) {
            ringing.clear()
        } else {
            if (!ringing.has(callOwner)) return
            if (answered) ringing.silenceAll()
            ringing.remove(callOwner)
        }
        playHeard()
    }

    /**
     * #844: the user declined or hung up [callOwner]. Its alert ends now and is
     * latched, so a later snapshot emission for the same ringing call cannot
     * start it again. Another ringing call is heard again.
     */
    @Synchronized
    fun silence(callOwner: String) {
        ringing.silence(callOwner)
        playHeard()
    }

    /** The user answered [callOwner]: nothing rings on, not even another call. */
    @Synchronized
    fun answered(callOwner: String) {
        ringing.silence(callOwner)
        ringing.silenceAll()
        playHeard()
    }

    /**
     * Telecom asks for quiet for [callOwner]: volume key or system call UI. That
     * silences every ringing call. Telecom passes our own request to silence it
     * back to us as well; that one is not the user's.
     */
    @Synchronized
    fun onSilencedByPlatform(callOwner: String) {
        if (!ringing.has(callOwner)) return
        if (SystemClock.elapsedRealtime() < ignoreSilenceUntilMs) {
            Log.i(TAG, "ring_silence_ignored reason=own_request")
            return
        }
        ringing.silenceAll()
        playHeard()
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
        if (active) stopPlayback()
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
    fun isRingingFor(callOwner: String): Boolean =
        playing?.owner == callOwner && (mediaPlayer != null || vibrator != null)

    private fun stopPlayback() {
        val stopped = playing
        cancelVibrationTasks()
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        playing = null
        if (stopped != null) {
            Log.i(TAG, "ring_stopped owner=${stopped.owner} account=${stopped.accountKey}")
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
     * ~10 ms later - not our stopPlayback, which only logs at call end). The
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
                owner = playing?.owner,
                silencedOwner = callOwner.takeIf(ringing::isSilenced),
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
        ignoreSilenceUntilMs = SystemClock.elapsedRealtime() + OWN_SILENCE_ECHO_MS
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

        /** How long Telecom may take to pass our own silence request back to us. */
        private const val OWN_SILENCE_ECHO_MS = 1_000L

        // Ring cadence: ~1 s vibrate, ~1 s pause, repeating.
        private val VIBRATION_PATTERN = longArrayOf(0, 1000, 1000)
        private const val VIBRATION_REPEAT_FROM = 0
    }
}
