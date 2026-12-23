package org.evensteven.phone.telecom

import android.telecom.DisconnectCause
import org.evensteven.phone.model.ScreeningNote
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallMatch
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.blockReason
import org.evensteven.phone.service.note

/** What to do with one ringing SIM call. The defaults ring normally. */
data class SimCallScreening(
    val decision: ScreeningDecision = ScreeningDecision.AllowRing,
    /** Android was already told not to ring for this call. */
    val ringerSilenced: Boolean = false,
    /** The reason to store for Recents, or null when there is none or it is stored already. */
    val reasonToRecord: RejectReason? = null,
)

/**
 * Hands the screening result of a SIM call to the in-call service. Android tells
 * the screening service no SIM, so there only the mildest choice of all SIMs was
 * applied; the in-call service knows the SIM and applies its own choice.
 *
 * A call is recognised by its creation time, which is the same in both services.
 * Bounded; a call that is not found rings normally.
 */
internal class ScreenedSimCalls(private val capacity: Int = 16) {
    private class Entry(val match: CallMatch, val told: ScreeningOutcome) {
        var reasonRecorded = told.blockReason != null
    }

    private val byCreation = LinkedHashMap<Long, Entry>()

    /** [told] is what Android was told; its reason, if any, is recorded by the caller. */
    @Synchronized
    fun put(createdMs: Long, match: CallMatch, told: ScreeningOutcome) {
        byCreation.remove(createdMs)
        byCreation[createdMs] = Entry(match, told)
        while (byCreation.size > capacity) byCreation.remove(byCreation.keys.first())
    }

    /** [line] is null while the SIM is not known; then the call gets what Android was told. */
    @Synchronized
    fun screeningOf(
        createdMs: Long,
        line: String?,
        decideForSim: (CallMatch, String) -> ScreeningDecision,
    ): SimCallScreening {
        val entry = byCreation[createdMs] ?: return SimCallScreening()
        val decision = if (line == null) entry.told.asDecision() else decideForSim(entry.match, line)
        val reason = decision.blockReason.takeUnless { entry.reasonRecorded }
        if (reason != null) entry.reasonRecorded = true
        return SimCallScreening(
            decision = decision,
            ringerSilenced = (entry.told as? ScreeningOutcome.Apply)?.action?.isSilent == true,
            reasonToRecord = reason,
        )
    }

    private fun ScreeningOutcome.asDecision(): ScreeningDecision = when (this) {
        is ScreeningOutcome.Apply -> ScreeningDecision.Apply(action, reason)
        is ScreeningOutcome.Reject -> ScreeningDecision.Reject(reason)
        is ScreeningOutcome.SilentReject -> ScreeningDecision.SilentReject(reason)
        ScreeningOutcome.Allow, ScreeningOutcome.NoResponse -> ScreeningDecision.AllowRing
    }

    private val ScreeningDecision.blockReason: RejectReason?
        get() = when (this) {
            is ScreeningDecision.Reject -> reason
            is ScreeningDecision.SilentReject -> reason
            is ScreeningDecision.Apply -> reason.takeIf { action.isSilent }
            ScreeningDecision.AllowRing, ScreeningDecision.Abandon -> null
        }
}

/** The ringing SIM calls that screening changed, until they are answered or gone. */
internal class ScreenedRinging<C : Any> {
    private val decisions = HashMap<C, ScreeningDecision>()
    private val silenceDue = HashSet<C>()

    fun add(call: C, decision: ScreeningDecision) {
        if (decision != ScreeningDecision.AllowRing) decisions[call] = decision
    }

    fun remove(call: C) {
        decisions.remove(call)
        silenceDue.remove(call)
    }

    fun clear() {
        decisions.clear()
        silenceDue.clear()
    }

    /** Android was not told yet to keep quiet for [call]. */
    fun needsSilence(call: C) {
        if (isQuiet(call)) silenceDue += call
    }

    /**
     * True when Android must be told now. It waits while another call rings,
     * because the request would silence that one too.
     */
    fun takeSilenceDue(anotherRings: Boolean): Boolean {
        if (anotherRings || silenceDue.isEmpty()) return false
        silenceDue.clear()
        return true
    }

    /**
     * [call] was answered, perhaps on a watch or headset: from now on it is an
     * ordinary call. True once, when the call had been quiet until now.
     */
    fun onAnswered(call: C): Boolean {
        val wasQuiet = isQuiet(call)
        remove(call)
        return wasQuiet
    }

    /** The app shows nothing of this call: it is silent, or being refused. */
    fun isHidden(call: C): Boolean = when (val decision = decisions[call]) {
        is ScreeningDecision.Reject, is ScreeningDecision.SilentReject -> true
        is ScreeningDecision.Apply -> decision.action == CallAction.SILENT
        else -> false
    }

    /** No tone, vibration, glyph or screen for this call. */
    fun isQuiet(call: C): Boolean =
        isHidden(call) || (decisions[call] as? ScreeningDecision.Apply)?.action?.isSilent == true

    /** The calls that may be primary: a quiet one only when there is no other. */
    fun foreground(calls: List<C>): List<C> = calls.filterNot(::isQuiet).ifEmpty { calls }

    /**
     * True when the user declined a quiet call outside the app (watch, headset).
     * Android reports that as REJECTED and a caller who gave up as MISSED. A call
     * refused by screening is also REJECTED, but keeps its reason.
     */
    fun wasDeclined(call: C, disconnectCode: Int?): Boolean =
        disconnectCode == DisconnectCause.REJECTED &&
            (decisions[call] as? ScreeningDecision.Apply)?.action?.isSilent == true

    fun note(call: C): ScreeningNote? = decisions[call]?.note

    /** The quiet call that needs its own notification, because [primary] has the usual one. */
    fun quietBeside(primary: C?, visible: List<C>, rings: (C) -> Boolean): C? =
        visible.firstOrNull { it != primary && isQuiet(it) && rings(it) }

    /** The calls the user may see. A quiet one comes last, so it never keeps another call from ringing. */
    fun visible(calls: List<C>): List<C> = calls.filterNot(::isHidden).sortedBy(::isQuiet)
}
