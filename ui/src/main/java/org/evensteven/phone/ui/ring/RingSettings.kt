package org.evensteven.phone.ui.ring

import org.evensteven.phone.model.CallPhase
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Per-account ring settings (#844): one independent policy for every calling
 * lane - each SIP account and each SIM - keyed by [RingAccountKeys].
 *
 * Pure JVM model: no Android types. The Android side (RingSettingsRepository,
 * IncomingRingController) only reads/writes it
 * and resolves the environment.
 */
data class AccountRingSettings(
    val tone: RingTone = RingTone.SystemDefault,
    /** No ring tone. Vibration still follows [vibrate]. */
    val silent: Boolean = false,
    /** Vibrate in addition to (or instead of) the tone. */
    val vibrate: Boolean = false,
    /** No tone and vibration forced on. Takes precedence over [silent]. */
    val vibrateOnly: Boolean = false,
) {
    /**
     * Exactly the platform's own behaviour: system default tone, no silent,
     * no vibration override. Describes the SETTING only: the incoming alert
     * itself is always app-owned now ([org.evensteven.phone.service.IncomingRingController]),
     * a SIM in this state rings with the system default tone through the app.
     */
    val isSystemDefault: Boolean
        get() = tone == RingTone.SystemDefault && !silent && !vibrate && !vibrateOnly

    companion object {
        val DEFAULT = AccountRingSettings()
    }
}

/** Where the ring tone for an account comes from. */
sealed interface RingTone {
    /** Follow [android.media.RingtoneManager.TYPE_RINGTONE]. */
    data object SystemDefault : RingTone

    /** A tone already on the device, as a content URI string. */
    data class Preinstalled(val uri: String) : RingTone

    /** A user-picked audio file copied into app storage (absolute path). */
    data class Custom(val path: String) : RingTone
}

/** Which transport owns the incoming call, for the platform-ring decision. */
enum class RingTransport { SIP, CELLULAR }

/** System ringer mode, mirrored as a pure enum for the policy. */
enum class RingerMode { NORMAL, VIBRATE, SILENT }

/** NotificationManager interruption filter (Do Not Disturb), mirrored pure. */
enum class InterruptionFilter { ALL, PRIORITY, ALARMS, NONE }

/** Everything the policy needs to know about the system around the call. */
data class RingEnvironment(
    val ringerMode: RingerMode = RingerMode.NORMAL,
    val interruptionFilter: InterruptionFilter = InterruptionFilter.ALL,
    val vibratorAvailable: Boolean = true,
    /** The system "vibrate while ringing" setting; set for SIM calls only. */
    val vibrateWhenRinging: Boolean = false,
    /**
     * Whether priority-only Do Not Disturb lets THIS caller through (starred,
     * contacts, repeat caller...). Null when Android cannot tell us (API < 33
     * or a refused query).
     */
    val callerPassesDnd: Boolean? = null,
    /**
     * The ringer mode the user chose. While priority-only Do Not Disturb is on
     * Android reports [ringerMode] SILENT to apps whatever the user chose (S25
     * evidence on #921). Null when it could not be read.
     */
    val userRingerMode: RingerMode? = null,
)

/**
 * A tone that can actually be played: either a content/system URI (played via
 * the content resolver) or a file path (custom tone in app storage).
 */
sealed interface ResolvedTone {
    data class UriTone(val uri: String) : ResolvedTone
    data class FileTone(val path: String) : ResolvedTone
}

/** The actual alert decided for one incoming call (never louder than the system). */
enum class RingMode { TONE, TONE_VIBRATE, VIBRATE_ONLY, SILENT }

/**
 * Outcome of [RingPolicy.resolve]. [tone] is non-null only when a tone should
 * actually play; [vibrate] only when vibration should actually run.
 */
data class RingDecision(
    val mode: RingMode,
    val tone: ResolvedTone? = null,
    val vibrate: Boolean = false,
    /** A custom tone file was missing/unreadable and the system default was used. */
    val fallbackToDefault: Boolean = false,
) {
    val hasAlert: Boolean get() = tone != null || vibrate
}

/**
 * Pure resolver from per-account settings + system environment to a concrete
 * [RingDecision]:
 *
 * - A missing/unreadable custom file falls back to the system default tone,
 *   never to silence (#844, #843).
 * - The system always wins: no tone unless ringer mode is NORMAL and DND is
 *   not a total-silence filter; no vibration when the ringer is SILENT.
 * - Under priority-only DND Android decides per caller: a caller it lets
 *   through alerts by the user's own ringer mode, any other caller is silent.
 * - `silent` removes the tone; `vibrateOnly` removes the tone and forces
 *   vibration (still bounded by the system).
 * - A Default line follows the phone's ringer mode: VIBRATE yields
 *   [RingMode.VIBRATE_ONLY] (no tone) instead of silence. An explicit
 *   `silent` line stays silent, and a non-default tone keeps the old rule.
 */
object RingPolicy {

    /**
     * The settings of [line] with the tone for unwanted callers. Without such a
     * tone the line keeps its own. A silent or vibrate-only line, or a phone that
     * is not in normal ringer mode, never gets louder by it.
     */
    fun withScreeningTone(
        line: AccountRingSettings,
        screening: AccountRingSettings,
        ringerMode: RingerMode,
    ): AccountRingSettings =
        if (line.silent || line.vibrateOnly || ringerMode != RingerMode.NORMAL ||
            screening.tone == RingTone.SystemDefault
        ) {
            line
        } else {
            line.copy(tone = screening.tone)
        }

    /** DND filters that still let calls alert. ALARMS/NONE suppress call alerts. */
    fun dndAllowsCallAlert(filter: InterruptionFilter, callerPassesDnd: Boolean? = null): Boolean =
        when (filter) {
            InterruptionFilter.ALL -> true
            InterruptionFilter.PRIORITY -> callerPassesDnd != false
            InterruptionFilter.ALARMS, InterruptionFilter.NONE -> false
        }

    /**
     * The ringer mode to obey. Only for a caller known to pass priority-only
     * DND is the reported mode replaced by the user's own; an unknown caller
     * keeps the reported one, so doubt never rings at night.
     */
    private fun effectiveRingerMode(environment: RingEnvironment): RingerMode =
        if (environment.interruptionFilter == InterruptionFilter.PRIORITY && environment.callerPassesDnd == true) {
            environment.userRingerMode ?: environment.ringerMode
        } else {
            environment.ringerMode
        }

    fun resolve(
        settings: AccountRingSettings,
        environment: RingEnvironment,
        systemDefaultUri: String?,
        customFileExists: Boolean,
    ): RingDecision {
        val dndAllows = dndAllowsCallAlert(environment.interruptionFilter, environment.callerPassesDnd)
        val ringerMode = effectiveRingerMode(environment)
        val soundAllowed = ringerMode == RingerMode.NORMAL && dndAllows
        val vibrationAllowed =
            ringerMode != RingerMode.SILENT && dndAllows && environment.vibratorAvailable

        var fallback = false
        val resolvedTone: ResolvedTone? = when (val tone = settings.tone) {
            RingTone.SystemDefault -> systemDefaultUri?.let { ResolvedTone.UriTone(it) }
            is RingTone.Preinstalled -> ResolvedTone.UriTone(tone.uri)
            is RingTone.Custom -> {
                if (customFileExists) {
                    ResolvedTone.FileTone(tone.path)
                } else {
                    // Never silence for a vanished file: fall back to the system default.
                    fallback = true
                    systemDefaultUri?.let { ResolvedTone.UriTone(it) }
                }
            }
        }

        val wantsTone = !settings.silent && !settings.vibrateOnly
        // #844 follow-phone: a Default line must never go silent in the
        // phone's VIBRATE mode (the platform itself would vibrate). Only the
        // Default line follows the phone; explicit silent/vibrate-only and a
        // chosen tone keep the old rules.
        val followsPhoneRinger = settings.tone == RingTone.SystemDefault &&
            !settings.silent && !settings.vibrateOnly
        val ringerWantsVibrate = followsPhoneRinger &&
            (ringerMode == RingerMode.VIBRATE || environment.vibrateWhenRinging)
        val wantsVibrate = settings.vibrateOnly || settings.vibrate || ringerWantsVibrate
        val tone = if (wantsTone && soundAllowed) resolvedTone else null
        val vibrate = wantsVibrate && vibrationAllowed
        val mode = when {
            tone != null && vibrate -> RingMode.TONE_VIBRATE
            tone != null -> RingMode.TONE
            vibrate -> RingMode.VIBRATE_ONLY
            else -> RingMode.SILENT
        }
        return RingDecision(mode = mode, tone = tone, vibrate = vibrate, fallbackToDefault = fallback)
    }

    /**
     * First Android version on which an app can ask whether Do Not Disturb lets
     * a caller through (`NotificationManager.matchesCallFilter`). From here on
     * `IN_CALL_SERVICE_RINGING` is declared true (`@bool/in_call_service_ringing`,
     * values-v33; keep both in step). Below it Android keeps ringing Default
     * SIM lines, because only Android knows the allowed callers there.
     */
    const val APP_RINGS_EVERY_SIM_SDK = 33

    /** True when Android's ringer, not the app, alerts for this line. */
    fun leftToPlatform(transport: RingTransport, settings: AccountRingSettings, sdk: Int): Boolean =
        transport == RingTransport.CELLULAR && sdk < APP_RINGS_EVERY_SIM_SDK && settings.isSystemDefault

    /**
     * True when Telecom's own ringer must be silenced (and retried, see
     * [RingSilenceRetries]) because the app owns the incoming ring (#844): every
     * SIM policy where `IN_CALL_SERVICE_RINGING` is declared, only non-default
     * ones below that. SIP is self-managed: there is no platform ringer.
     */
    fun needsPlatformSilencing(transport: RingTransport, settings: AccountRingSettings, sdk: Int): Boolean =
        transport == RingTransport.CELLULAR && !leftToPlatform(transport, settings, sdk)

    /**
     * A second SIM call during a live one gets the short call-waiting tone in
     * the earpiece, never the looping ringtone. Telecom used to play it, but
     * leaves it to the app with `IN_CALL_SERVICE_RINGING`. A line the user made
     * silent or vibrate-only stays quiet.
     */
    fun playsCallWaitingTone(settings: AccountRingSettings): Boolean =
        !settings.silent && !settings.vibrateOnly

    /**
     * How strongly a call on a line with [settings] alerts right now: 2 with a
     * tone, 1 with vibration only, 0 not at all. Chooses between calls that ring
     * together. While Android is still being asked whether Do Not Disturb lets the
     * caller through ([dndPending]) the call counts as let through; the verdict
     * comes a moment later and decides again. A question that failed stays
     * unknown, and [resolve] says what is heard then.
     */
    fun alertLevel(
        settings: AccountRingSettings,
        environment: RingEnvironment,
        callWaiting: Boolean,
        dndPending: Boolean,
    ): Int {
        if (callWaiting) return if (playsCallWaitingTone(settings)) 2 else 0
        val decision = resolve(
            settings,
            if (dndPending) environment.copy(callerPassesDnd = true) else environment,
            systemDefaultUri = "default",
            customFileExists = true,
        )
        return if (decision.tone != null) 2 else if (decision.vibrate) 1 else 0
    }

    /**
     * What one call means for a new incoming one. [heldHere] is true when this
     * phone put it on hold; when only the far end did, the user is still
     * listening to that call. The same goes for a call [parkedByApp] because a
     * SIM call came in, also after that SIM call gave up: its caller may ring
     * again at once.
     */
    fun occupancy(phase: CallPhase?, heldHere: Boolean, parkedByApp: Boolean = false): LineOccupancy = when (phase) {
        CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE -> LineOccupancy.ENGAGED
        CallPhase.ON_HOLD -> if (heldHere && !parkedByApp) LineOccupancy.PARKED else LineOccupancy.ENGAGED
        null, CallPhase.IDLE, CallPhase.INCOMING, CallPhase.DISCONNECTING, CallPhase.ENDED -> LineOccupancy.FREE
    }

    /**
     * True when the user put the SIM call [callId] on hold: the same call was
     * talking just before, and no other SIM call is there that could be the
     * reason. A held call that is merely in front again, because a ringing one
     * gave up, is not a decision of the user.
     */
    fun userParkedSimCall(
        previousId: String?,
        previousPhase: CallPhase?,
        callId: String?,
        phase: CallPhase?,
        otherSimCall: Boolean,
    ): Boolean = callId != null && callId == previousId && !otherSimCall &&
        previousPhase == CallPhase.ACTIVE && phase == CallPhase.ON_HOLD

    /**
     * True when an incoming call gets the call-waiting tone instead of the full
     * ring; see [RingArbiter]. A call that was already parked leaves the phone free to ring:
     * the user may have put it down. But an active SIP call is parked by the
     * app because the SIM call arrives, and that user still has the phone at
     * the ear, so a call that [wasWaiting] keeps waiting.
     */
    fun isCallWaiting(others: LineOccupancy, wasWaiting: Boolean): Boolean = when (others) {
        LineOccupancy.ENGAGED -> true
        LineOccupancy.PARKED -> wasWaiting
        LineOccupancy.FREE -> false
    }
}

/** How the other calls occupy the user while one rings, least to most. */
enum class LineOccupancy { FREE, PARKED, ENGAGED }

/**
 * Bounded retry schedule for the platform-ringer silence request while a SIM
 * call rings (#844). S25 evidence (issue #844, 2026-12-22): one
 * `silenceRinger()` 0.6 s before Samsung's own ringtone player started was a
 * no-op, so the request is repeated while the call is still ringing.
 *
 * Attempt 1 is immediate. Each later attempt runs only if the controller still
 * owns the same ringing call: answer, decline, end, silence or a newer call
 * cancels the schedule (see IncomingRingController.syncPlatformSilence). On a compliant
 * Telecom the platform never rings and the retries are no-ops; on an OEM that
 * ignores `IN_CALL_SERVICE_RINGING` they stop its player.
 */
object RingSilenceRetries {
    /** Delay after attempt N before attempt N+1; its length bounds the retries. */
    private val DELAYS_AFTER_MS = longArrayOf(700L, 1500L)

    /** One immediate attempt plus one per entry in [DELAYS_AFTER_MS]. */
    val MAX_ATTEMPTS: Int = 1 + DELAYS_AFTER_MS.size

    /** Delay in ms to wait after [attempt] before the next one, or null when done. */
    fun delayAfter(attempt: Int): Long? = DELAYS_AFTER_MS.getOrNull(attempt - 1)
}

/**
 * #878: how a missed-call/message notice may alert for one line. Channel
 * sound and vibration are immutable after creation (API 26+), so the alert is
 * chosen by picking a channel family, never by editing an existing channel.
 */
enum class NoticeAlert {
    /** Today's channels: channel sound and vibration unchanged. */
    LEGACY,

    /** Notice is shown, with no sound and no vibration. */
    SILENT,

    /** Notice is shown, with no sound; the channel may vibrate. */
    VIBRATE,
}

/**
 * #878: per-line channel family for missed-call and message notices.
 *
 * Precedence: an explicit vibrate-only line gets the silent-vibrate family;
 * a silent line is fully quiet (issue #878 acceptance: no sound AND no
 * vibration, even when the separate vibrate switch is also on); anything
 * else keeps the legacy channels exactly as before. An unknown/missing line
 * ([settings] null, or the repository default) fails open to legacy.
 */
object NoticeChannelPolicy {
    fun alertFor(settings: AccountRingSettings?): NoticeAlert = when {
        settings == null -> NoticeAlert.LEGACY
        settings.vibrateOnly -> NoticeAlert.VIBRATE
        settings.silent -> NoticeAlert.SILENT
        else -> NoticeAlert.LEGACY
    }
}

/**
 * Stable account keys for ring settings: SIP accounts by their persisted id,
 * SIMs by subscription id (falling back to slot index, then handle id, when
 * the subscription id is unavailable).
 */
object RingAccountKeys {
    const val SIP_PREFIX = "sip:"
    const val SIM_PREFIX = "sim:"
    const val SIM_SLOT_PREFIX = "sim-slot:"
    const val SIM_HANDLE_PREFIX = "sim-handle:"
    const val SIM_UNKNOWN = "sim:unknown"

    /** Not a line: holds the one tone for callers the user wants to recognise as unwanted. */
    const val SCREENING = "screening"

    fun sip(accountId: String): String = SIP_PREFIX + accountId

    fun sim(subscriptionId: Int?, slotIndex: Int?, handleId: String?): String = when {
        subscriptionId != null && subscriptionId == Int.MAX_VALUE -> SIM_UNKNOWN
        subscriptionId != null && subscriptionId >= 0 -> SIM_PREFIX + subscriptionId
        slotIndex != null && slotIndex == Int.MAX_VALUE -> SIM_UNKNOWN
        slotIndex != null && slotIndex >= 0 -> SIM_SLOT_PREFIX + slotIndex
        !handleId.isNullOrBlank() -> SIM_HANDLE_PREFIX + handleId
        else -> SIM_UNKNOWN
    }

    fun isSip(key: String): Boolean = key.startsWith(SIP_PREFIX)

    fun isSim(key: String): Boolean = key.startsWith(SIM_PREFIX) ||
        key.startsWith(SIM_SLOT_PREFIX) || key.startsWith(SIM_HANDLE_PREFIX)

    /**
     * Consent-only SIM line key (ES-PEI23 obs4 repair): the subscription id
     * when it names this SIM, else the SIM handle id — NEVER the physical slot.
     * A slot key follows whichever SIM sits in the slot, so consent keyed by it
     * would alias lines across SIM swaps; the handle id is the SIM's own
     * identity and stays with it wherever it is moved. null when neither names
     * the SIM: consent then has no line at all and fails closed (never send).
     */
    fun consentSim(subscriptionId: Int?, handleId: String?): String? = when {
        subscriptionId != null && subscriptionId >= 0 && subscriptionId != Int.MAX_VALUE ->
            SIM_PREFIX + subscriptionId
        !handleId.isNullOrBlank() -> SIM_HANDLE_PREFIX + handleId
        else -> null
    }
}

/**
 * One-line persistence codec for [AccountRingSettings] (SharedPreferences
 * value per account). URL-encodes uri/path so separators can never corrupt the
 * record; an unparsable value decodes to the default, never to silence.
 */
object RingSettingsCodec {
    private const val VERSION = "v1"

    fun encode(settings: AccountRingSettings): String {
        val tone = when (val t = settings.tone) {
            RingTone.SystemDefault -> "system"
            is RingTone.Preinstalled -> "uri:" + encodeValue(t.uri)
            is RingTone.Custom -> "file:" + encodeValue(t.path)
        }
        return listOf(
            "v=$VERSION",
            "tone=$tone",
            "silent=${if (settings.silent) 1 else 0}",
            "vibrate=${if (settings.vibrate) 1 else 0}",
            "vibrateOnly=${if (settings.vibrateOnly) 1 else 0}",
        ).joinToString(";")
    }

    fun decode(raw: String?): AccountRingSettings {
        if (raw.isNullOrBlank()) return AccountRingSettings.DEFAULT
        val fields = raw.split(';').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
        }.toMap()
        if (fields["v"] != VERSION) return AccountRingSettings.DEFAULT
        val tone = when {
            fields["tone"] == "system" -> RingTone.SystemDefault
            fields["tone"]?.startsWith("uri:") == true ->
                RingTone.Preinstalled(decodeValue(fields.getValue("tone").removePrefix("uri:")))
            fields["tone"]?.startsWith("file:") == true ->
                RingTone.Custom(decodeValue(fields.getValue("tone").removePrefix("file:")))
            else -> RingTone.SystemDefault
        }
        return AccountRingSettings(
            tone = tone,
            silent = fields["silent"] == "1",
            vibrate = fields["vibrate"] == "1",
            vibrateOnly = fields["vibrateOnly"] == "1",
        )
    }

    private fun encodeValue(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun decodeValue(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}

/**
 * Display label for a copied custom tone path
 * (`<sanitized account>__<original name>.<ext>`).
 */
fun customToneLabel(path: String): String {
    val name = java.io.File(path).name
    return name.substringAfter("__", name).substringBeforeLast('.')
}

