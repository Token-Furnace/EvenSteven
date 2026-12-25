package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.LineOccupancy
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingPolicy
import org.evensteven.phone.ui.ring.RingTransport

/** One call, SIP or SIM, as far as ringing is concerned (#844). */
data class RingCall(
    /** Unique over both transports. */
    val owner: String,
    val transport: RingTransport,
    /** Key of the line's ring settings, see [RingAccountKeys]. */
    val accountKey: String,
    val lineLabel: String,
    /** The call is incoming and neither side has answered or ended it. */
    val ringing: Boolean,
    /** What this call means for another one that rings. */
    val occupancy: LineOccupancy,
    /** Call screening asked for this call to be shown without a ring. */
    val screenedSilent: Boolean = false,
    /** Call screening asked for the tone for unwanted callers, see [RingPolicy.withScreeningTone]. */
    val screeningTone: Boolean = false,
    /** The caller as a tel: or sip: URI, null when hidden. */
    val callerUri: String? = null,
    /** Telecom's own Do Not Disturb verdict, null when it gave none. */
    val suppressedByDnd: Boolean? = null,
)

/** The one call that may be heard now: its full ring, or only the call-waiting tone. */
data class RingSound(val call: RingCall, val callWaiting: Boolean)

/** What the phone's audio mode says about calls. RINGING is Telecom's mode while a SIM call rings. */
enum class CallAudioMode { NONE, RINGING, COMMUNICATION, CELLULAR }

/**
 * What the phone's audio tells about calls that are not in our list.
 *
 * [voiceStream]: some app plays or records call audio right now. Our own ringing
 * calls have no such stream, and a parked one only for a few seconds: the SIP
 * engine's hold beep. Android does not say whose stream it is, so it counts as
 * somebody talking, but only for as long as it lasts.
 */
data class PhoneAudio(val mode: CallAudioMode = CallAudioMode.NONE, val voiceStream: Boolean = false)

/**
 * What the call states cannot tell, carried from one decision to the next.
 *
 * [ringing]: the ringing calls, oldest first. [answered], [silenced]: those the
 * user took or wants quiet (Telecom and the SIP engine keep reporting them as
 * ringing for a moment). [userOnCall]: the user was on one of our calls while
 * this ring was going on. [sipMode]: our SIP engine set the audio mode and has not
 * released it since. It does so only when its last call is gone, and a new one
 * that already rings counts: then the mode stays for as long as that one rings.
 * A SIM call's own mode only covers it, so nothing but no mode at all ends it.
 * [unrungByAndroid]: SIM calls that Android's own ringer never started for,
 * because a call it does not ring for was ringing first.
 */
data class RingMemory(
    val ringing: Set<String> = emptySet(),
    val answered: Set<String> = emptySet(),
    val silenced: Set<String> = emptySet(),
    val userOnCall: Boolean = false,
    val sipMode: Boolean = false,
    val unrungByAndroid: Set<String> = emptySet(),
)

/**
 * [wanting]: the calls that still want to ring, oldest first. [sound]: the one
 * to hear. [unanswered]: every call Android's own ringer could ring for, also
 * those to be kept quiet. [memory] goes into the next decision.
 * [awaitsSipRelease]: no SIP call is left but its audio mode is. Decide again
 * soon, also when nothing rings, or the next app's call would pass for ours.
 */
data class RingVerdict(
    val wanting: List<RingCall>,
    val sound: RingSound?,
    val unanswered: List<RingCall>,
    val memory: RingMemory,
    val awaitsSipRelease: Boolean = false,
)

/**
 * True when Android's ringer alerts for [call], because its line is
 * [leftToPlatform] and no other call kept that ringer from starting.
 */
fun RingVerdict.rungByAndroid(call: RingCall, leftToPlatform: (RingCall) -> Boolean): Boolean =
    call.owner !in memory.unrungByAndroid && leftToPlatform(call)

/**
 * The SIM call Android's own ringer must be kept quiet for, or null. A call
 * [rungByAndroid] keeps that ringer, unless call screening silenced the call:
 * then Android is told too, but not while it rings for a call the user wants to hear.
 */
fun RingVerdict.simCallToSilence(leftToPlatform: (RingCall) -> Boolean): RingCall? =
    unanswered.lastOrNull { call ->
        call.transport == RingTransport.CELLULAR && (!rungByAndroid(call, leftToPlatform) ||
            (call.screenedSilent && wanting.none { rungByAndroid(it, leftToPlatform) }))
    }

/**
 * Decides which ringing call is heard, and how (#844). A pure function: the
 * same calls, audio and memory always give the same answer.
 *
 * It is given ALL calls of both transports each time anything changes, never a
 * change of one of them, so no two callers can hold different ideas of who is
 * talking.
 *
 * Rules, in this order:
 *
 * 1. Hearing safety: while any call is [LineOccupancy.ENGAGED], was just
 *    answered here, or another app is in a call, the phone may be at the user's
 *    ear. Nothing rings in full; the ringing call gets the call-waiting tone.
 * 2. That stays so while one of our calls is only parked: the user still
 *    listens to a call parked before the ring began only when this memory says
 *    they were on a call while it rang (#827: a ringing SIM call beside a live
 *    SIP call also lands here, with the SIP call simply still active). A call
 *    parked before the ring began does not hold it back, and another app's
 *    call does so only until it ends.
 * 3. With no other call left the ringing one rings in full.
 * 4. Of several ringing calls the one with the strongest alert is heard (see
 *    [RingPolicy.alertLevel]), the newest among equals: a call that would be
 *    silent never takes the ring away from one that would be heard.
 *
 * [alertLevel] tells how strongly a call would alert, given whether it is a waiting one.
 */
fun decideRing(
    calls: List<RingCall>,
    audio: PhoneAudio,
    memory: RingMemory,
    alertLevel: (RingCall, callWaiting: Boolean) -> Int,
): RingVerdict {
    val byOwner = calls.filter { it.ringing }.associateBy { it.owner }
    val ringing = memory.ringing.filterTo(LinkedHashSet()) { it in byOwner }.apply { addAll(byOwner.keys) }
    val answered = memory.answered intersect byOwner.keys
    val silenced = memory.silenced intersect byOwner.keys

    // Android rings only for the first of the calls that ring together.
    val unrung = memory.unrungByAndroid.filterTo(HashSet()) { it in byOwner }
    val first = ringing.firstOrNull()?.let(byOwner::get)
    if (first != null && (first.transport == RingTransport.SIP || first.screenedSilent || first.owner in unrung)) {
        ringing.filterTo(unrung) { it !in memory.ringing && byOwner[it]?.transport == RingTransport.CELLULAR }
    }

    val sipCall = calls.any { it.transport == RingTransport.SIP && it.occupancy != LineOccupancy.FREE }
    val sipMode = sipCall || (memory.sipMode && audio.mode != CallAudioMode.NONE)
    val userOnCall = ringing.isNotEmpty() && RingPolicy.isCallWaiting(
        others = calls.maxOfOrNull { if (it.owner in answered) LineOccupancy.ENGAGED else it.occupancy }
            ?: LineOccupancy.FREE,
        wasWaiting = memory.userOnCall,
    )
    // Not remembered: our own hold beep looks the same, and a parked call would
    // then keep the whole ring down to the waiting tone.
    val callWaiting = userOnCall || anotherAppTalks(calls, audio, sipMode)

    val unanswered = ringing.mapNotNull(byOwner::get).filter { it.owner !in answered }
    val wanting = unanswered.filter { it.owner !in silenced && !it.screenedSilent }
    // maxByOrNull keeps the first of equals, so newest first.
    val heard = if (wanting.size > 1) {
        wanting.asReversed().maxByOrNull { alertLevel(it, callWaiting) }
    } else {
        wanting.firstOrNull()
    }
    return RingVerdict(
        wanting = wanting,
        sound = heard?.let { RingSound(it, callWaiting) },
        unanswered = unanswered,
        memory = RingMemory(ringing, answered, silenced, userOnCall, sipMode, unrung),
        awaitsSipRelease = sipMode && !sipCall,
    )
}

/**
 * True when the user is in a call of another app (WhatsApp, Teams), which is
 * not in [calls]. A voice stream always proves it. The audio mode alone does so
 * only when none of our own calls explains it: a parked call keeps the mode.
 */
private fun anotherAppTalks(calls: List<RingCall>, audio: PhoneAudio, sipMode: Boolean): Boolean =
    audio.voiceStream || when (audio.mode) {
        CallAudioMode.NONE, CallAudioMode.RINGING -> false
        CallAudioMode.COMMUNICATION -> !sipMode
        // Beside a SIP call Telecom sets this mode already while the SIM call only rings.
        CallAudioMode.CELLULAR -> calls.none { it.transport == RingTransport.CELLULAR }
    }

/**
 * Bridges short gaps in another app's voice stream (#844): a call that changes
 * its audio device or connects has none for a moment, and one unlucky look must
 * not start the full ring at the ear. The price: after a call that did end the
 * full ring comes up to [HOLD_MS] later, on the call-waiting tone until then.
 */
class VoiceStreamHold {
    private var lastHeardAt: Long? = null

    /** Whether somebody is to be taken as talking at [nowMs], given what is [live] right now. */
    fun talking(live: Boolean, nowMs: Long): Boolean {
        if (live) lastHeardAt = nowMs
        return lastHeardAt?.let { nowMs - it < HOLD_MS } ?: false
    }

    companion object {
        const val HOLD_MS = 2_000L
    }
}

/**
 * Knows when a call signal tone may be our own (#844). Our SIP engine plays one
 * for about 1.2 s after an answered call ended (emulator proof, rows 5 and 6).
 * Android lists it as call audio without naming the app, so it would pass for
 * somebody talking and turn the full ring back into the waiting tone. Only
 * signal tones are excused, never a voice, and only for [TONE_MS].
 */
class EngineEndTone {
    private var answered = emptySet<String>()
    private var endedAt: Long? = null

    /** Give it all [calls] at every look: it notices by itself that one ended. */
    fun mayPlay(calls: List<RingCall>, nowMs: Long): Boolean {
        val now = calls.filter { it.transport == RingTransport.SIP && it.occupancy != LineOccupancy.FREE }
            .mapTo(HashSet()) { it.owner }
        if (!now.containsAll(answered)) endedAt = nowMs
        answered = now
        return endedAt?.let { nowMs - it < TONE_MS } ?: false
    }

    companion object {
        const val TONE_MS = 2_000L
    }
}

/** Keeps the [RingMemory] between two [decideRing] calls and notes what the user does. */
class RingArbiter {
    private var memory = RingMemory()

    fun decide(
        calls: List<RingCall>,
        audio: PhoneAudio = PhoneAudio(),
        alertLevel: (RingCall, callWaiting: Boolean) -> Int,
    ): RingVerdict = decideRing(calls, audio, memory, alertLevel).also { memory = it.memory }

    /** The user took this call: from now on it counts as a live call. */
    fun answered(owner: String) {
        if (isRinging(owner)) memory = memory.copy(answered = memory.answered + owner)
    }

    /** The user declined this call: it is quiet, any other may ring. */
    fun declined(owner: String) {
        if (isRinging(owner)) memory = memory.copy(silenced = memory.silenced + owner)
    }

    /** The user asked for quiet: every call that rings now stays quiet, a later one rings. */
    fun silenceRinging() {
        memory = memory.copy(silenced = memory.silenced + memory.ringing)
    }

    fun isRinging(owner: String): Boolean = owner in memory.ringing
}
