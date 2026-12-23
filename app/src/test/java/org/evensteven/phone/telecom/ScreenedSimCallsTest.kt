package org.evensteven.phone.telecom

import android.telecom.DisconnectCause
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallMatch
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.ScreeningRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenedSimCallsTest {
    private val hidden = CallMatch.Rules(listOf(CallRule.HIDDEN))
    private val reason = RejectReason.WITHHELD
    private val calls = ScreenedSimCalls(capacity = 2)

    private fun lookUp(created: Long, line: String?, actions: ScreeningActions) =
        calls.screeningOf(created, line) { match, sim -> ScreeningRules.decide(match, actions, listOf(sim)) }

    private fun choice(action: CallAction) = ScreeningActions().with("sim:1", CallRule.HIDDEN, action)

    @Test fun `the known SIM gets its own choice, for every action`() {
        calls.put(1, hidden, ScreeningOutcome.Allow)
        for (action in listOf(CallAction.WARN, CallAction.TONE, CallAction.SILENT_NOTIFY, CallAction.SILENT)) {
            assertEquals(ScreeningDecision.Apply(action, reason), lookUp(1, "sim:1", choice(action)).decision)
        }
        assertEquals(ScreeningDecision.AllowRing, lookUp(1, "sim:1", choice(CallAction.OFF)).decision)
        assertEquals(ScreeningDecision.Reject(reason), lookUp(1, "sim:1", choice(CallAction.REJECT)).decision)
    }

    @Test fun `an unknown SIM gets only what Android was told`() {
        val strict = ScreeningActions().with(ScreeningActions.ALL_LINES, CallRule.HIDDEN, CallAction.REJECT)
        calls.put(1, hidden, ScreeningOutcome.Apply(CallAction.WARN, reason))
        assertEquals(ScreeningDecision.Apply(CallAction.WARN, reason), lookUp(1, null, strict).decision)
        calls.put(2, hidden, ScreeningOutcome.Allow)
        assertEquals(ScreeningDecision.AllowRing, lookUp(2, null, strict).decision)
    }

    @Test fun `a call without a screening result rings normally`() {
        calls.put(1, hidden, ScreeningOutcome.Allow)
        assertEquals(SimCallScreening(), lookUp(99, "sim:1", choice(CallAction.REJECT)))
    }

    @Test fun `the oldest result is dropped first`() {
        (1L..3L).forEach { calls.put(it, hidden, ScreeningOutcome.Allow) }
        val reject = choice(CallAction.REJECT)
        assertEquals(ScreeningDecision.AllowRing, lookUp(1, "sim:1", reject).decision)
        assertEquals(ScreeningDecision.Reject(reason), lookUp(3, "sim:1", reject).decision)
    }

    @Test fun `the reason is recorded once`() {
        calls.put(1, hidden, ScreeningOutcome.Allow)
        assertEquals(reason, lookUp(1, "sim:1", choice(CallAction.SILENT)).reasonToRecord)
        assertNull(lookUp(1, "sim:1", choice(CallAction.SILENT)).reasonToRecord)

        calls.put(2, hidden, ScreeningOutcome.Apply(CallAction.SILENT_NOTIFY, reason))
        val alreadyStored = lookUp(2, "sim:1", choice(CallAction.SILENT))
        assertNull(alreadyStored.reasonToRecord)
        assertTrue(alreadyStored.ringerSilenced)
        assertFalse(lookUp(1, "sim:1", choice(CallAction.SILENT)).ringerSilenced)

        calls.put(3, hidden, ScreeningOutcome.Allow)
        assertNull("a warned call is not a silenced one", lookUp(3, "sim:1", choice(CallAction.WARN)).reasonToRecord)
    }

    private fun apply(action: CallAction) = ScreeningDecision.Apply(action, reason)

    @Test fun `a silent call is hidden while ringing and appears once answered`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("silent", apply(CallAction.SILENT))
        assertEquals(emptyList<String>(), ringing.visible(listOf("silent")))
        assertTrue("a SIP call must now make way", ringing.onAnswered("silent"))
        assertEquals(listOf("silent"), ringing.visible(listOf("silent")))
        assertFalse(ringing.onAnswered("silent"))
        assertNull(ringing.note("silent"))
    }

    @Test fun `a second real call is the only one seen during a silent one`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("silent", apply(CallAction.SILENT))
        ringing.add("friend", ScreeningDecision.AllowRing)
        assertEquals(listOf("friend"), ringing.visible(listOf("silent", "friend")))
        assertFalse(ringing.isQuiet("friend"))
        assertFalse(ringing.onAnswered("friend"))
    }

    @Test fun `a quiet call with notification never comes before a ringing one`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("quiet", apply(CallAction.SILENT_NOTIFY))
        assertEquals(listOf("friend", "quiet"), ringing.visible(listOf("quiet", "friend")))
        assertTrue(ringing.isQuiet("quiet"))
        assertFalse(ringing.isHidden("quiet"))
    }

    @Test fun `a call being refused is never shown, warned and toned calls always are`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("refused", ScreeningDecision.Reject(reason))
        ringing.add("warn", apply(CallAction.WARN))
        ringing.add("tone", apply(CallAction.TONE))
        assertEquals(listOf("warn", "tone"), ringing.visible(listOf("refused", "warn", "tone")))
        assertFalse(ringing.isQuiet("warn") || ringing.isQuiet("tone"))
        assertEquals("tone", ringing.note("tone")?.action)
    }

    @Test fun `a quiet call is primary only when there is no other`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("quiet", apply(CallAction.SILENT_NOTIFY))
        assertEquals(listOf("active"), ringing.foreground(listOf("active", "quiet")))
        assertEquals(listOf("quiet"), ringing.foreground(listOf("quiet")))
    }

    @Test fun `only a decline of a quiet call forgets its reason`() {
        val ringing = ScreenedRinging<String>()
        ringing.add("silent", apply(CallAction.SILENT))
        ringing.add("notify", apply(CallAction.SILENT_NOTIFY))
        ringing.add("warn", apply(CallAction.WARN))
        ringing.add("refused", ScreeningDecision.Reject(reason))
        assertTrue(ringing.wasDeclined("silent", DisconnectCause.REJECTED))
        assertTrue(ringing.wasDeclined("notify", DisconnectCause.REJECTED))
        assertFalse("the caller gave up", ringing.wasDeclined("notify", DisconnectCause.MISSED))
        assertFalse(ringing.wasDeclined("notify", null))
        assertFalse(ringing.wasDeclined("warn", DisconnectCause.REJECTED))
        assertFalse("screening refused it", ringing.wasDeclined("refused", DisconnectCause.REJECTED))
        ringing.onAnswered("notify")
        assertFalse(ringing.wasDeclined("notify", DisconnectCause.REJECTED))
    }

    @Test fun `Android is told to keep quiet once the other call stops ringing`() {
        val ringing = ScreenedRinging<String>()
        ringing.needsSilence("ordinary")
        assertFalse(ringing.takeSilenceDue(anotherRings = false))
        ringing.add("quiet", apply(CallAction.SILENT_NOTIFY))
        ringing.needsSilence("quiet")
        assertFalse(ringing.takeSilenceDue(anotherRings = true))
        assertTrue(ringing.takeSilenceDue(anotherRings = false))
        assertFalse(ringing.takeSilenceDue(anotherRings = false))
    }

    @Test fun `an answered or ended quiet call needs no silence any more`() {
        val ringing = ScreenedRinging<String>()
        for (end in listOf<(String) -> Unit>({ ringing.onAnswered(it) }, { ringing.remove(it) }, { ringing.clear() })) {
            ringing.add("quiet", apply(CallAction.SILENT))
            ringing.needsSilence("quiet")
            end("quiet")
            assertFalse(ringing.takeSilenceDue(anotherRings = false))
        }
    }

    @Test fun `a quiet call beside another gets its own notification until answered`() {
        val ringing = ScreenedRinging<String>()
        fun beside(primary: String, vararg all: String) =
            ringing.quietBeside(primary, ringing.visible(all.toList())) { it != "held" }
        assertEquals(null, beside("active", "active", "held", "quiet"))
        ringing.add("quiet", apply(CallAction.SILENT_NOTIFY))
        ringing.add("hidden", apply(CallAction.SILENT))
        assertEquals("quiet", beside("active", "active", "held", "hidden", "quiet"))
        assertEquals(null, beside("quiet", "quiet"))
        assertEquals(null, beside("active", "active", "hidden"))
        ringing.onAnswered("quiet")
        assertEquals(null, beside("active", "active", "quiet"))
    }
}
