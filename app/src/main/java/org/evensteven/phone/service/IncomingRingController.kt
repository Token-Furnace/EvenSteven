package org.evensteven.phone.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.app.NotificationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.ring.AccountRingSettings
import org.evensteven.phone.ring.InterruptionFilter
import org.evensteven.phone.ring.ResolvedTone
import org.evensteven.phone.ring.RingDecision
import org.evensteven.phone.ring.RingEnvironment
import org.evensteven.phone.ring.RingMode
import org.evensteven.phone.ring.RingPolicy
import org.evensteven.phone.ring.RingRequests
import org.evensteven.phone.ring.RingSilenceEcho
import org.evensteven.phone.ring.RingSilenceRetries
import org.evensteven.phone.ring.RingTone
import org.evensteven.phone.ring.RingTransport
import org.evensteven.phone.ring.RingerMode
import org.evensteven.phone.ring.VibrationReassert
import java.io.File
import java.util.concurrent.Executors

/**
 * Owns incoming-call ringing for both transports (#844): resolves the
 * per-account policy, plays the tone looped and/or vibrates, and stops on
 * answer/decline/end.
 *
 * This replaces the notification-channel sound for SIP calls (#843) and for
 * SIM calls silences Telecom's ringtone before alerting per account policy.
 * EvenStevenInCallService declares `IN_CALL_SERVICE_RINGING`, so the platform
 * leaves ringing to the app and a SIM with the default policy rings here too;
 * because OEMs (Samsung, S25 evidence) can start their own player anyway the
 * silence request is retried on a bounded schedule while the call rings. One
 * owner token at a time: a new incoming call stops the previous alert, so the
 * two transports can never ring over each other. When the ringing one ends and
 * the other transport's call still rings, that one takes over (RingRequests).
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
    private var ownerIsWaiting = false
    private var waitingTone: ToneGenerator? = null

    // Do Not Disturb caller queries run here; see start().
    private val dndQueries = Executors.newSingleThreadExecutor()
    private var ringGeneration = 0

    // #844 vibration re-assert (see armVibration): scheduled ticks and the
    // state they must re-check before touching the vibrator again.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vibrationTasks = ArrayList<Runnable>()
    private var vibrationToken: String? = null
    private var vibrationWanted = false

    // #844: who still wants to ring, and which owners the user/platform
    // silenced. The latter is latched so a later snapshot emission for the same
    // still-ringing call cannot re-arm the tone.
    private val requests = RingRequests()

    // #844 lab hook (see setLabWavRingEngineActive): while true the lab WAV
    // ring engine owns the ring and this controller starts nothing.
    private var labWavRingEngineActive = false

    // #844 S25 SIM-ring fix: bounded silenceRinger() retries while the call
    // rings (see RingSilenceRetries), on the same main-thread handler as the
    // vibration re-assert. All on the main thread like the rest.
    private var silenceAttempts = 0
    private var silenceOwner: String? = null
    private val silenceRetry = Runnable { attemptPlatformSilence() }

    // #844: our own silenceRinger() request echoes back as
    // InCallService.onSilenceRinger (AOSP: TelecomServiceImpl ->
    // InCallController.silenceRinger -> inCallService.silenceRinger()). Each
    // request excuses one such callback (RingSilenceEcho).
    private val silenceEcho = RingSilenceEcho()

    /**
     * Starts (or keeps) ringing for [callOwner]. Idempotent for the same
     * owner; a different owner replaces the previous alert.
     *
     * For a SIM, Telecom's own ringtone is silenced first and then retried
     * while the call rings (it may already have started, or start late - see
     * the S25 race note below). The per-account decision alerts for every SIM
     * policy, the default one included.
     *
     * [callerUri] is the caller (null when hidden) and [suppressedByDnd]
     * Telecom's own Do Not Disturb verdict when it gave one; both only matter
     * under priority-only DND. [callWaiting] means another call is live:
     * the user gets the call-waiting tone, and the ring if that call ends first.
     */
    @Synchronized
    fun start(
        callOwner: String,
        transport: RingTransport,
        ringAccountKey: String,
        lineLabel: String,
        callerUri: Uri? = null,
        suppressedByDnd: Boolean? = null,
        callWaiting: Boolean = false,
    ) {
        if (owner == callOwner && accountKey == ringAccountKey && ownerIsWaiting == callWaiting) return
        val silenced = requests.isSilenced(callOwner)
        // A silenced call must not take the ring away from another one.
        if (silenced && owner != null && owner != callOwner) return
        requests.put(transport, callOwner) {
            start(callOwner, transport, ringAccountKey, lineLabel, callerUri, suppressedByDnd, callWaiting)
        }
        stopLocked()
        ownerIsWaiting = callWaiting

        // Latched silence or the lab WAV engine owning the ring: keep the owner
        // token (so a later stop callback is exact) but start no tone, no
        // vibration and ask Telecom to silence nothing.
        val suppression = when {
            labWavRingEngineActive -> "lab_wav_engine"
            silenced -> "silenced"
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

        val settings = repository.get(ringAccountKey)
        if (RingPolicy.leftToPlatform(transport, settings, Build.VERSION.SDK_INT)) {
            owner = callOwner
            accountKey = ringAccountKey
            Log.i(TAG, "ring_left_to_platform account=$ringAccountKey label=$lineLabel")
            return
        }
        val ownsPlatformRing = RingPolicy.needsPlatformSilencing(transport, settings, Build.VERSION.SDK_INT)
        if (callWaiting) {
            owner = callOwner
            accountKey = ringAccountKey
            if (ownsPlatformRing) schedulePlatformSilence(callOwner)
            val started = RingPolicy.playsCallWaitingTone(settings) && startWaitingTone()
            Log.i(TAG, "ring_call_waiting account=$ringAccountKey transport=$transport tone_started=$started")
            return
        }

        owner = callOwner
        accountKey = ringAccountKey

        // #844 S25 fix: EvenStevenInCallService declares
        // IN_CALL_SERVICE_RINGING, so Telecom should leave ringing to us for
        // EVERY SIM policy, the default one included. The platform ringer is
        // still silenced (bounded retries) because OEMs can start their own
        // player anyway. Race: Telecom may start it before InCallService is
        // bound, or ~0.6 s after our first request (S25 evidence) - the retries
        // shrink that window; a dialer cannot remove it completely.
        if (ownsPlatformRing) schedulePlatformSilence(callOwner)

        val reported = readEnvironment().copy(callerPassesDnd = suppressedByDnd?.not())
        val alert = { environment: RingEnvironment ->
            alertLocked(callOwner, transport, ringAccountKey, lineLabel, settings, environment, ownsPlatformRing)
        }
        if (reported.interruptionFilter == InterruptionFilter.PRIORITY && reported.callerPassesDnd == null) {
            // The query may wait for a contacts lookup, so never on the main
            // thread. Every stop path bumps the generation: a late answer for a
            // call that was answered, ended or silenced starts nothing.
            val generation = ringGeneration
            dndQueries.execute {
                val passes = queryCallerPassesDnd(callerUri)
                mainHandler.post {
                    synchronized(this) {
                        if (generation == ringGeneration) alert(reported.copy(callerPassesDnd = passes))
                    }
                }
            }
        } else {
            alert(reported)
        }
    }

    /** Resolves the policy for the current owner and starts its tone and vibration. */
    private fun alertLocked(
        callOwner: String,
        transport: RingTransport,
        ringAccountKey: String,
        lineLabel: String,
        settings: AccountRingSettings,
        reported: RingEnvironment,
        ownsPlatformRing: Boolean,
    ) {
        val environment = reported.let {
            // Telecom's ringer honoured this setting; the app replaced it for SIM lines.
            if (transport == RingTransport.CELLULAR) it.copy(vibrateWhenRinging = vibrateWhenRinging()) else it
        }
        val systemDefaultUri = runCatching {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)?.toString()
        }.getOrNull()
        val customFileExists = (settings.tone as? RingTone.Custom)?.let { tone ->
            File(tone.path).let { it.exists() && it.canRead() }
        } ?: true
        val decision = RingPolicy.resolve(settings, environment, systemDefaultUri, customFileExists)

        val toneStarted = decision.tone?.let { startTone(it) } ?: false
        // #910's delayed + re-asserted vibration; the policy (including the
        // follow-phone ringer rule, #917) is the resolver's decision.
        if (decision.vibrate) armVibration(callOwner)

        Log.i(
            TAG,
            "ring_decision account=$ringAccountKey transport=$transport label=$lineLabel " +
                "mode=${decision.mode} tone=${toneToken(decision)} vibrate=${decision.vibrate} " +
                "fallback=${decision.fallbackToDefault} ringer=${environment.ringerMode} " +
                "user_ringer=${environment.userRingerMode} dnd=${environment.interruptionFilter} " +
                "caller_passes_dnd=${environment.callerPassesDnd} " +
                "platform_silence=${if (ownsPlatformRing) "owned" else "n/a"} " +
                "tone_started=$toneStarted"
        )
        if (decision.mode == RingMode.SILENT && !decision.hasAlert) {
            Log.i(TAG, "ring_silent account=$ringAccountKey transport=$transport")
        }
    }

    /**
     * Stops ringing. With a non-null [callOwner] only that owner is stopped, so
     * a stale end callback for an old call can never kill a newer alert. If
     * the other transport's call is still ringing, it rings from here on.
     */
    @Synchronized
    fun stop(callOwner: String? = null) {
        if (callOwner == null) {
            requests.clear()
            stopLocked()
            return
        }
        requests.remove(callOwner)
        if (callOwner != owner) return
        stopLocked()
        requests.next()?.invoke()
    }

    /**
     * #844: the InCallService silence callback (volume-down or the system call
     * UI). Our own [silencePlatformRinger] request echoes back here 40-170 ms
     * later (S25 evidence), so one callback per own request is ignored and the
     * app-owned ring keeps playing; anything else is a real silence and latches
     * the owner.
     *
     * Returns false only for an echo, so the caller keeps its owner token.
     */
    @Synchronized
    fun onPlatformSilenceRequested(callOwner: String? = null): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (silenceEcho.onCallback(now) == RingSilenceEcho.Verdict.ECHO) {
            Log.i(TAG, "ring_silence_ignored reason=echo_of_own_silence token=$callOwner")
            return false
        }
        silence(callOwner)
        return true
    }

    /**
     * #844: the user or the platform asked for silence. Stops the alert and
     * latches the owner so a later snapshot emission for the same ringing call
     * cannot start it again. With a non-null [callOwner] only that owner is
     * affected, so a stale silence callback can never kill a newer alert. No
     * other call takes over: the user just asked for quiet, or answered.
     */
    @Synchronized
    fun silence(callOwner: String? = null) {
        val target = callOwner ?: owner ?: return
        requests.silence(target)
        if (target == owner) stopLocked()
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

    /** True while this owner is the active ring. Used by tests/diagnostics. */
    @Synchronized
    fun isRingingFor(callOwner: String): Boolean = owner == callOwner && (mediaPlayer != null || vibrator != null)

    private fun stopLocked() {
        ringGeneration += 1
        // #844: answer/decline/end/silence/new owner all land here - the
        // platform-silence retries must never outlive the ringing call.
        mainHandler.removeCallbacks(silenceRetry)
        silenceOwner = null
        silenceAttempts = 0
        val stoppedOwner = owner
        val stoppedAccount = accountKey
        cancelVibrationTasks()
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        runCatching { waitingTone?.release() }
        waitingTone = null
        ownerIsWaiting = false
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

    /** The network-style call-waiting beep, mixed into the live call's audio. */
    private fun startWaitingTone(): Boolean = runCatching {
        val generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, WAITING_TONE_VOLUME)
        waitingTone = generator
        // The tone carries its own cadence and repeats until released.
        generator.startTone(ToneGenerator.TONE_SUP_CALL_WAITING)
    }.getOrElse {
        Log.w(TAG, "ring_waiting_tone_failed category=${it.javaClass.simpleName}")
        false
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
                silencedOwner = callOwner.takeIf(requests::isSilenced),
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

    @Suppress("DEPRECATION")
    private fun vibrateWhenRinging(): Boolean = runCatching {
        Settings.System.getInt(appContext.contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 0) != 0
    }.getOrDefault(false)

    /**
     * Asks Android whether priority-only DND lets the caller through: the same
     * query Telecom makes. Null means unknown. Blocks; never on the main thread.
     */
    private fun queryCallerPassesDnd(callerUri: Uri?): Boolean? {
        val notifications = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || notifications == null) return null
        return runCatching {
            // A hidden caller matches no contact, but still passes "calls from anyone".
            notifications.matchesCallFilter(callerUri ?: Uri.fromParts("tel", "", null))
        }.onFailure {
            Log.w(TAG, "ring_dnd_query_failed category=${it.javaClass.simpleName}")
        }.getOrNull()
    }

    /** The user's own ringer mode; see [RingEnvironment.userRingerMode]. */
    private fun userRingerMode(): RingerMode? =
        when (Settings.Global.getInt(appContext.contentResolver, Settings.Global.MODE_RINGER, -1)) {
            AudioManager.RINGER_MODE_NORMAL -> RingerMode.NORMAL
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            else -> null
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
            userRingerMode = userRingerMode(),
        )
    }

    /**
     * Starts the bounded [RingSilenceRetries] schedule for [callOwner]. The
     * next attempt runs only while this controller still owns that same
     * ringing call; [stopLocked] cancels the schedule on every stop path.
     */
    private fun schedulePlatformSilence(callOwner: String) {
        mainHandler.removeCallbacks(silenceRetry)
        silenceOwner = callOwner
        silenceAttempts = 0
        attemptPlatformSilence()
    }

    @Synchronized
    private fun attemptPlatformSilence() {
        val expectedOwner = silenceOwner ?: return
        if (owner != expectedOwner) return
        silenceAttempts += 1
        val attempt = silenceAttempts
        silencePlatformRinger(attempt)
        val next = RingSilenceRetries.delayAfter(attempt)
        if (next == null) {
            Log.i(TAG, "ring_platform_silence done attempts=$attempt")
        } else {
            mainHandler.postDelayed(silenceRetry, next)
        }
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
    private fun silencePlatformRinger(attempt: Int): Boolean {
        val tm = telecomManager
        if (tm == null) {
            Log.w(TAG, "ring_platform_silence attempt=$attempt result=no-telecom")
            return false
        }
        // The echo of this request arrives as onSilenceRinger: see
        // onPlatformSilenceRequested and RingSilenceEcho.
        silenceEcho.onRequest(SystemClock.elapsedRealtime())
        val result = runCatching { tm.silenceRinger() }
        return result.fold(
            onSuccess = {
                Log.i(TAG, "ring_platform_silence attempt=$attempt result=ok")
                true
            },
            onFailure = {
                silenceEcho.onRequestRefused() // A refused request has no echo.
                Log.w(TAG, "ring_platform_silence attempt=$attempt result=refused category=${it.javaClass.simpleName}")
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

        /** ToneGenerator volume, 0-100: audible, but under the other party's voice. */
        private const val WAITING_TONE_VOLUME = 60

        // Ring cadence: ~1 s vibrate, ~1 s pause, repeating.
        private val VIBRATION_PATTERN = longArrayOf(0, 1000, 1000)
        private const val VIBRATION_REPEAT_FROM = 0
    }
}
