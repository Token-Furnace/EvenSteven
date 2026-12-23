package org.evensteven.phone.ring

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
    /** The caller as a tel: or sip: URI, null when hidden. */
    val callerUri: String? = null,
    /** Telecom's own Do Not Disturb verdict, null when it gave none. */
    val suppressedByDnd: Boolean? = null,
)

/** The one call that may be heard now: its full ring, or only the call-waiting tone. */
data class RingSound(val call: RingCall, val callWaiting: Boolean)

/**
 * Decides which ringing call is heard, and how (#844).
 *
 * It is given ALL calls of both transports each time anything changes, never a
 * change of one of them, so no two callers can hold different ideas of who is
 * talking. It remembers only what the call states cannot tell:
 *
 * - which ringing calls were answered or silenced here (Telecom and the SIP
 *   engine keep reporting them as ringing for a moment);
 * - whether the user was on a call while this ring was going on.
 *
 * Rules, in this order:
 *
 * 1. Hearing safety: while any call is [LineOccupancy.ENGAGED], or was just
 *    answered here, the phone may be at the user's ear. Nothing rings in full;
 *    the ringing call gets the call-waiting tone.
 * 2. That stays so while the other call is only parked: the app itself parks an
 *    active SIP call when a SIM call comes in, and the user still listens. A
 *    call that was parked before the ring began does not hold it back.
 * 3. With no other call left the ringing one rings in full.
 * 4. Of several ringing calls the one with the strongest alert is heard (see
 *    [RingPolicy.alertLevel]), the newest among equals: a call that would be
 *    silent never takes the ring away from one that would be heard.
 *
 * A call in another app (WhatsApp, Teams) is not in the list; the audio mode
 * shows it. Our own calls set that mode too, so it only counts when none of
 * them can explain it.
 */
class RingArbiter {
    /** Ringing calls, oldest first. */
    private val ringing = LinkedHashSet<String>()
    private val answered = HashSet<String>()
    private val silenced = HashSet<String>()
    private var userOnCall = false

    /**
     * [wanting]: the calls that still want to ring, oldest first. [sound]: the
     * one to hear. [unanswered]: every call Android's own ringer could ring for,
     * also those to be kept quiet.
     */
    class Decision(val wanting: List<RingCall>, val sound: RingSound?, val unanswered: List<RingCall>)

    /** [alertLevel] tells how strongly a call would alert, given whether it is a waiting one. */
    fun decide(
        calls: List<RingCall>,
        audioModeShowsCall: Boolean = false,
        alertLevel: (RingCall, callWaiting: Boolean) -> Int,
    ): Decision {
        val byOwner = calls.filter { it.ringing }.associateBy { it.owner }
        ringing.retainAll(byOwner.keys)
        ringing += byOwner.keys
        answered.retainAll(byOwner.keys)
        silenced.retainAll(byOwner.keys)

        val ours = calls.maxOfOrNull { if (it.owner in answered) LineOccupancy.ENGAGED else it.occupancy }
            ?: LineOccupancy.FREE
        val others = if (ours == LineOccupancy.FREE && audioModeShowsCall) LineOccupancy.ENGAGED else ours
        userOnCall = ringing.isNotEmpty() && RingPolicy.isCallWaiting(others, wasWaiting = userOnCall)

        val unanswered = ringing.mapNotNull(byOwner::get).filter { it.owner !in answered }
        val wanting = unanswered.filter { it.owner !in silenced && !it.screenedSilent }
        // maxByOrNull keeps the first of equals, so newest first.
        val heard = if (wanting.size > 1) {
            wanting.asReversed().maxByOrNull { alertLevel(it, userOnCall) }
        } else {
            wanting.firstOrNull()
        }
        return Decision(wanting, heard?.let { RingSound(it, callWaiting = userOnCall) }, unanswered)
    }

    /** The user took this call: from now on it counts as a live call. */
    fun answered(owner: String) {
        if (owner in ringing) answered += owner
    }

    /** The user declined this call: it is quiet, any other may ring. */
    fun declined(owner: String) {
        if (owner in ringing) silenced += owner
    }

    /** The user asked for quiet: every call that rings now stays quiet, a later one rings. */
    fun silenceRinging() {
        silenced += ringing
    }

    fun isRinging(owner: String): Boolean = owner in ringing
}
