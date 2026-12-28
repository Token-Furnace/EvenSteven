package org.evensteven.phone.service

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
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
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ring.CallAudioMode
import org.evensteven.phone.ring.EngineEndTone
import org.evensteven.phone.ui.ring.InterruptionFilter
import org.evensteven.phone.ring.PhoneAudio
import org.evensteven.phone.ui.ring.ResolvedTone
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ring.RingArbiter
import org.evensteven.phone.ring.RingCall
import org.evensteven.phone.ui.ring.RingDecision
import org.evensteven.phone.ui.ring.RingEnvironment
import org.evensteven.phone.ui.ring.RingMode
import org.evensteven.phone.ui.ring.RingPolicy
import org.evensteven.phone.ring.RingSilenceEcho
import org.evensteven.phone.ui.ring.RingSilenceRetries
import org.evensteven.phone.ring.RingSound
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.ui.ring.RingTransport
import org.evensteven.phone.ring.RingVerdict
import org.evensteven.phone.ui.ring.RingerMode
import org.evensteven.phone.ring.VibrationReassert
import org.evensteven.phone.ring.VoiceStreamHold
import org.evensteven.phone.ring.rungByAndroid
import org.evensteven.phone.ring.simCallToSilence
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
 * silence request is retried on a bounded schedule while the call rings.
 *
 * Who is heard, and whether as a ring or as a call-waiting tone, is decided in
 * one place, [RingArbiter], from all calls of both transports: each transport
 * registers a [setSource] and calls [sync] when one of its calls changes. This
 * class only plays the result, one alert at a time.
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

    // Android waits for the tone to fade out, up to 3 s when the audio route just
    // changed (emulator proof). The full ring that follows must not wait for it.
    // Each release has its own thread, or a slow one would keep the next tone beeping.
    private val toneReleases = Executors.newCachedThreadPool()

    // Do Not Disturb caller queries run here; see start().
    private val dndQueries = Executors.newSingleThreadExecutor()
    private var ringGeneration = 0

    // #844 vibration re-assert (see armVibration): scheduled ticks and the
    // state they must re-check before touching the vibrator again.
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vibrationTasks = ArrayList<Runnable>()
    private var vibrationToken: String? = null
    private var vibrationWanted = false

    // #844: the single decision on who is heard, and the calls it is made from.
    private val arbiter = RingArbiter()
    private val voiceHold = VoiceStreamHold()
    private val engineEndTone = EngineEndTone()
    private val sources = LinkedHashMap<RingTransport, () -> List<RingCall>>()

    /** Android's answer per ringing call whether Do Not Disturb lets it through; null = it cannot tell. */
    private val dndVerdicts = HashMap<String, Boolean?>()
    private val recheck = Runnable { sync() }

    // #844 lab hook (see setLabWavRingEngineActive): while true the lab WAV
    // ring engine owns the ring and this controller starts nothing.
    private var labWavRingEngineActive = false

    // #844 S25 SIM-ring fix: bounded silenceRinger() retries while the call
    // rings (see RingSilenceRetries), on the same main-thread handler as the
    // vibration re-assert. All on the main thread like the rest.
    private var silenceAttempts = 0
    private var silenceTarget: SilenceTarget? = null
    private val silenceRetry = Runnable { attemptPlatformSilence() }

    // #844: our own silenceRinger() request echoes back as
    // InCallService.onSilenceRinger (AOSP: TelecomServiceImpl ->
    // InCallController.silenceRinger -> inCallService.silenceRinger()). Each
    // request excuses one such callback (RingSilenceEcho).
    private val silenceEcho = RingSilenceEcho()

    /** Registers where the calls of [transport] are read from, on the main thread. */
    @Synchronized
    fun setSource(transport: RingTransport, calls: () -> List<RingCall>) {
        sources[transport] = calls
    }

    /**
     * Reads all calls again and makes the alert match them: starts, changes or
     * stops it. Call it after every change of a call; without a change it does
     * nothing.
     */
    @Synchronized
    fun sync() {
        mainHandler.removeCallbacks(recheck)
        val calls = sources.values.flatMap { it() }
        dndVerdicts.keys.retainAll(calls.mapTo(HashSet()) { it.owner })
        val environment by lazy(LazyThreadSafetyMode.NONE) { readEnvironment() }
        val alertLevel = { call: RingCall, callWaiting: Boolean ->
            RingPolicy.alertLevel(
                settingsFor(call),
                environmentFor(call, environment),
                callWaiting,
                dndPending = call.suppressedByDnd == null && call.owner !in dndVerdicts,
            )
        }
        val audio = readPhoneAudio(calls)
        var decision = arbiter.decide(calls, audio, alertLevel)
        if (labWavRingEngineActive && decision.wanting.isNotEmpty()) {
            decision.wanting.forEach {
                Log.i(
                    TAG,
                    "ring_suppressed reason=lab_wav_engine account=${it.accountKey} " +
                        "transport=${it.transport} label=${it.lineLabel}"
                )
            }
            arbiter.silenceRinging()
            decision = arbiter.decide(calls, audio, alertLevel)
        }
        val sound = decision.sound
        val unchanged = owner == sound?.call?.owner && accountKey == sound?.call?.accountKey &&
            ownerIsWaiting == (sound?.callWaiting ?: false)
        // Stop first: a full ring must be gone before anything else happens.
        if (!unchanged) stopLocked()
        if (!labWavRingEngineActive) syncPlatformSilence(decision)
        if (!unchanged && sound != null) startLocked(sound, decision.rungByAndroid(sound.call, ::leftToPlatform))
        // Another app's call begins and ends without telling us, and so does our
        // SIP engine's hold on the audio mode after its last call.
        if (sound != null || decision.awaitsSipRelease) mainHandler.postDelayed(recheck, RECHECK_MS)
    }

    /**
     * What the phone's audio says about calls we are not told of. The mode is not
     * enough: Telecom's MODE_RINGTONE hides another app's MODE_IN_COMMUNICATION
     * while a SIM call rings, and our own parked call keeps that mode. So the
     * streams are read too; Android names their usage but not their app. Our
     * ringtone has another usage, and a [ToneGenerator] is not listed. The tone
     * our SIP engine plays when a call ends is listed: see [EngineEndTone].
     */
    private fun readPhoneAudio(calls: List<RingCall>): PhoneAudio {
        val now = SystemClock.elapsedRealtime()
        val endTone = engineEndTone.mayPlay(calls, now)
        val manager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return PhoneAudio()
        val mode = when (runCatching { manager.mode }.getOrNull()) {
            AudioManager.MODE_IN_COMMUNICATION -> CallAudioMode.COMMUNICATION
            AudioManager.MODE_IN_CALL -> CallAudioMode.CELLULAR
            AudioManager.MODE_RINGTONE -> CallAudioMode.RINGING
            else -> CallAudioMode.NONE
        }
        val usages = runCatching {
            manager.activePlaybackConfigurations.mapTo(HashSet()) { it.audioAttributes.usage }
        }.getOrDefault(emptySet())
        val plays = AudioAttributes.USAGE_VOICE_COMMUNICATION in usages ||
            (AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING in usages && !endTone)
        val records = runCatching {
            manager.activeRecordingConfigurations.any {
                it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
        }.getOrDefault(false)
        return PhoneAudio(mode, voiceStream = voiceHold.talking(plays || records, now))
    }

    /** The ring settings of the line [call] is on, with the tone for unwanted callers if screening asked for it. */
    private fun settingsFor(call: RingCall): AccountRingSettings {
        // #844 audit: an unidentifiable line must fall back to DEFAULT policy,
        // never a repository lookup under a shared key (cross-line bleed).
        if (call.accountKey == RingAccountKeys.SIM_UNKNOWN_REFUSED ||
            call.accountKey == RingAccountKeys.SIP_UNKNOWN_REFUSED
        ) {
            return AccountRingSettings.DEFAULT
        }
        val line = repository.get(call.accountKey)
        if (!call.screeningTone) return line
        return RingPolicy.withScreeningTone(line, repository.get(RingAccountKeys.SCREENING), readRingerMode())
    }

    private fun leftToPlatform(call: RingCall): Boolean =
        RingPolicy.leftToPlatform(call.transport, settingsFor(call), Build.VERSION.SDK_INT)

    /** [environment] as it applies to [call]. */
    private fun environmentFor(call: RingCall, environment: RingEnvironment): RingEnvironment = environment.copy(
        callerPassesDnd = call.suppressedByDnd?.not() ?: dndVerdicts[call.owner],
        // Telecom's ringer honoured this setting; the app replaced it for SIM lines.
        vibrateWhenRinging = call.transport == RingTransport.CELLULAR && vibrateWhenRinging(),
    )

    /**
     * Starts the alert for [sound]. The per-account decision alerts for every
     * SIM policy, the default one included. With another call live the user
     * gets the call-waiting tone, and the ring if that call ends first.
     */
    private fun startLocked(sound: RingSound, rungByAndroid: Boolean) {
        val callOwner = sound.call.owner
        val transport = sound.call.transport
        val ringAccountKey = sound.call.accountKey
        val lineLabel = sound.call.lineLabel
        owner = callOwner
        accountKey = ringAccountKey
        ownerIsWaiting = sound.callWaiting

        val settings = settingsFor(sound.call)
        if (rungByAndroid) {
            Log.i(TAG, "ring_left_to_platform account=$ringAccountKey label=$lineLabel")
            return
        }
        if (sound.callWaiting) {
            val started = RingPolicy.playsCallWaitingTone(settings) && startWaitingTone()
            Log.i(TAG, "ring_call_waiting account=$ringAccountKey transport=$transport tone_started=$started")
            return
        }

        val ownsPlatformRing = transport == RingTransport.CELLULAR
        val callerUri = sound.call.callerUri?.let(Uri::parse)
        val reported = environmentFor(sound.call, readEnvironment())
        val alert = { environment: RingEnvironment ->
            alertLocked(callOwner, transport, ringAccountKey, lineLabel, settings, environment, ownsPlatformRing)
        }
        if (reported.interruptionFilter == InterruptionFilter.PRIORITY && reported.callerPassesDnd == null &&
            callOwner !in dndVerdicts
        ) {
            // The query may wait for a contacts lookup, so never on the main
            // thread. Every stop path bumps the generation: a late answer for a
            // call that was answered, ended or silenced starts nothing.
            val generation = ringGeneration
            dndQueries.execute {
                val passes = queryCallerPassesDnd(callerUri)
                mainHandler.post {
                    synchronized(this) {
                        if (generation == ringGeneration) {
                            dndVerdicts[callOwner] = passes
                            // A caller that is not let through leaves the ring to another call.
                            sync()
                            if (generation == ringGeneration) alert(reported.copy(callerPassesDnd = passes))
                        }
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
        environment: RingEnvironment,
        ownsPlatformRing: Boolean,
    ) {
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
     * The user answered [callOwner]. Tell it before the call's own state
     * changes: from here on the phone may be at the ear, so another call that
     * still rings only gets the call-waiting tone.
     */
    @Synchronized
    fun answered(callOwner: String) {
        arbiter.answered(callOwner)
        sync()
    }

    /**
     * The user declined or hung up [callOwner]. It is quiet at once, although
     * Telecom reports it as ringing for a moment longer; another call that
     * still rings is heard now.
     */
    @Synchronized
    fun declined(callOwner: String) {
        arbiter.declined(callOwner)
        sync()
    }

    /**
     * #844: Telecom's silence callback (volume-down or the system call UI). Our
     * own [silencePlatformRinger] request echoes back here 40-170 ms later (S25
     * evidence), so one callback per own request and [listener] is ignored;
     * anything else is the user asking for quiet, which holds for every call
     * that rings now.
     *
     * [callOwner] is the call the callback was addressed to, if any: one for a
     * call that no longer rings changes nothing.
     */
    @Synchronized
    fun onPlatformSilenceRequested(listener: RingSilenceEcho.Listener, callOwner: String? = null) {
        if (silenceEcho.onCallback(listener, SystemClock.elapsedRealtime()) == RingSilenceEcho.Verdict.ECHO) {
            Log.i(TAG, "ring_silence_ignored reason=echo_of_own_silence listener=$listener")
            return
        }
        if (callOwner != null && !arbiter.isRinging(callOwner)) return
        arbiter.silenceRinging()
        sync()
    }

    /**
     * #844 lab hook for the WAV ring engine: while [active] this controller
     * starts no tone, no vibration and requests no platform-ringer silencing -
     * the lab engine is the single ring owner in its `use_files` mode. Turning
     * it on also stops an alert already playing; a call that rang meanwhile
     * stays quiet afterwards. Wired by the integrator to the
     * engine; every other caller leaves it false.
     */
    @Synchronized
    fun setLabWavRingEngineActive(active: Boolean) {
        if (labWavRingEngineActive == active) return
        labWavRingEngineActive = active
        Log.i(TAG, "ring_lab_wav_engine active=$active")
        sync()
    }

    /** True while the lab WAV ring engine owns incoming ringing (#844). */
    @Synchronized
    fun isLabWavRingEngineActive(): Boolean = labWavRingEngineActive

    private fun stopLocked() {
        ringGeneration += 1
        val stoppedOwner = owner
        val stoppedAccount = accountKey
        cancelVibrationTasks()
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        waitingTone?.let { tone -> toneReleases.execute { runCatching { tone.release() } } }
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
                silencedOwner = null, // A silenced call is never the owner: see sync().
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
        if (notifications == null) return null
        val caller = callerUri ?: Uri.fromParts("tel", "", null)
        // API 33+ (TIRAMISU): matchesCallFilter exists on the platform; call directly.
        // The SDK stub throws RuntimeException, caught by runCatching -> null fail-safe.
        // Below API 33: method absent; early return null (fail-safe, unchanged semantics).
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                notifications.matchesCallFilter(caller)
            }.onFailure {
                Log.w(TAG, "ring_dnd_query_failed category=${it.javaClass.simpleName}")
            }.getOrNull()
        } else {
            null
        }
    }

    /** The user's own ringer mode; see [RingEnvironment.userRingerMode]. */
    private fun userRingerMode(): RingerMode? =
        when (Settings.Global.getInt(appContext.contentResolver, Settings.Global.MODE_RINGER, -1)) {
            AudioManager.RINGER_MODE_NORMAL -> RingerMode.NORMAL
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            else -> null
        }

    private fun readRingerMode(): RingerMode =
        when ((appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            else -> RingerMode.NORMAL
        }

    private fun readEnvironment(): RingEnvironment {
        val notifications = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val filter = when (notifications?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> InterruptionFilter.PRIORITY
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> InterruptionFilter.ALARMS
            NotificationManager.INTERRUPTION_FILTER_NONE -> InterruptionFilter.NONE
            else -> InterruptionFilter.ALL
        }
        return RingEnvironment(
            ringerMode = readRingerMode(),
            interruptionFilter = filter,
            vibratorAvailable = runCatching { vibrator()?.hasVibrator() == true }.getOrDefault(true),
            userRingerMode = userRingerMode(),
        )
    }

    /** The SIM call Telecom must not ring for, and what is heard meanwhile. */
    private data class SilenceTarget(val simOwner: String, val heardOwner: String?, val callWaiting: Boolean)

    /**
     * Runs the bounded [RingSilenceRetries] schedule while a SIM call of ours
     * is unanswered, also when another call is the one heard or this one must be
     * quiet. It starts again when that changes, because an OEM's player may
     * start then (S25 evidence: ~0.6 s after our first request); a dialer
     * cannot remove that window completely.
     */
    private fun syncPlatformSilence(decision: RingVerdict) {
        val sim = decision.simCallToSilence(::leftToPlatform)
        val target = sim?.let {
            SilenceTarget(it.owner, decision.sound?.call?.owner, decision.sound?.callWaiting == true)
        }
        if (target == silenceTarget) return
        mainHandler.removeCallbacks(silenceRetry)
        silenceTarget = target
        silenceAttempts = 0
        if (target != null) attemptPlatformSilence()
    }

    @Synchronized
    private fun attemptPlatformSilence() {
        if (silenceTarget == null) return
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

        /** How often a ringing phone looks for another app's call. */
        private const val RECHECK_MS = 500L

        // Ring cadence: ~1 s vibrate, ~1 s pause, repeating.
        private val VIBRATION_PATTERN = longArrayOf(0, 1000, 1000)
        private const val VIBRATION_REPEAT_FROM = 0
    }
}
