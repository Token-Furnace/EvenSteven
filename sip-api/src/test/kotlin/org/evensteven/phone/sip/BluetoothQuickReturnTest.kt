package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.AudioRoute.BLUETOOTH
import org.evensteven.phone.model.AudioRoute.EARPIECE
import org.evensteven.phone.model.AudioRoute.SPEAKER
import org.evensteven.phone.model.AudioRoute.WIRED_HEADSET
import org.evensteven.phone.sip.BluetoothQuickReturn.Action
import org.evensteven.phone.sip.BluetoothQuickReturn.Event
import org.evensteven.phone.sip.BluetoothQuickReturn.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothQuickReturnTest {

    private val quick = BluetoothQuickReturn()

    private fun tap(route: AudioRoute, at: Long, linkKept: Boolean = false, call: String = "a") =
        quick.on(Event.Chosen(call, route, at, linkKept))

    private fun report(
        route: AudioRoute,
        at: Long,
        headset: Boolean = true,
        linkUp: Boolean = false,
        call: String = "a"
    ) = quick.on(Event.Reported(call, route, headset, linkUp, at))

    private fun due(call: String? = "a", active: Boolean = true) = quick.on(Event.RepeatDue(call, active))

    @Test
    fun repeatsOnceWhenTelecomFallsBackToThePhone() {
        // Report order of the stuck S20 return: Bluetooth twice without a link, then the phone.
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_500)
        report(BLUETOOTH, 1_510)
        report(BLUETOOTH, 1_570)
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_580))
        assertEquals("already planned", Action.KEEP, report(EARPIECE, 1_590))
        assertEquals(Action.REPEAT, due())
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_900))
        assertEquals("one repeat only", Action.STOP_DELAY, due())
    }

    @Test
    fun theLateSpeakerReportOfTheFirstTapDoesNotCancelTheRepair() {
        tap(SPEAKER, 1_000)
        tap(BLUETOOTH, 1_200)
        report(SPEAKER, 1_210)
        report(BLUETOOTH, 1_220)
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_300))
        assertEquals(Action.REPEAT, due())
    }

    @Test
    fun speakerReportedAfterTelecomAnsweredIsAChoice() {
        for (answer in listOf(BLUETOOTH, EARPIECE)) {
            tap(SPEAKER, 1_000)
            tap(BLUETOOTH, 1_200)
            report(answer, 1_210)
            assertEquals(Action.STOP_DELAY, report(SPEAKER, 1_220))
            assertEquals(State.Idle, quick.state)
        }
    }

    @Test
    fun aRefusedRequestIsNeverRepeatedButTheNextTapIsCovered() {
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_200)
        quick.on(Event.Refused)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_300))
        assertEquals(Action.STOP_DELAY, due())
        tap(BLUETOOTH, 1_400)
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_500))
    }

    @Test
    fun thePhoneIsObeyedOnceTheNewLinkWasUp() {
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_500)
        report(BLUETOOTH, 1_600, linkUp = true)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_700))
    }

    @Test
    fun onlyInTheShortWindows() {
        val window = BluetoothQuickReturn.OLD_LINK_WINDOW_MS
        for ((gap, action) in listOf(window to Action.START_DELAY, window + 1 to Action.STOP_DELAY)) {
            tap(EARPIECE, 1_000)
            tap(BLUETOOTH, 1_000 + gap)
            assertEquals(action, report(EARPIECE, 1_010 + gap))
        }
        val fallback = BluetoothQuickReturn.FALLBACK_WINDOW_MS
        for ((wait, action) in listOf(fallback to Action.START_DELAY, fallback + 1 to Action.STOP_DELAY)) {
            tap(EARPIECE, 1_000)
            tap(BLUETOOTH, 1_500)
            assertEquals(action, report(EARPIECE, 1_500 + wait))
        }
    }

    @Test
    fun notForAnotherCall() {
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_200)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_300, call = "b"))
        report(EARPIECE, 1_310)
        assertEquals(Action.STOP_DELAY, due(call = "b"))
        tap(EARPIECE, 1_400)
        tap(BLUETOOTH, 1_500, call = "b")
        assertEquals("the leave belonged to call a", Action.STOP_DELAY, report(EARPIECE, 1_600, call = "b"))
        tap(EARPIECE, 2_000)
        tap(BLUETOOTH, 2_100)
        report(EARPIECE, 2_200)
        assertEquals("ended", Action.STOP_DELAY, due(call = null, active = false))
    }

    /**
     * Every order of up to [DEPTH] events of one call, 10 ms apart. The rules are
     * stated on the history, not on the machine's own states.
     */
    @Test
    fun everyOrderOfEventsKeepsTheRules() {
        var repeats = 0
        val history = ArrayList<Step>()
        fun walk(state: State) {
            if (history.size == DEPTH) return
            for (step in Step.values()) {
                val machine = BluetoothQuickReturn()
                // Replays the history: the public class is tested, not only next().
                history.forEachIndexed { i, s -> machine.on(s.event(10L * i)) }
                assertEquals(state, machine.state)
                val action = machine.on(step.event(10L * history.size))
                history.add(step)
                if (action == Action.REPEAT) repeats++
                val text = history.joinToString()
                if (step != Step.DUE) assertTrue(text, action != Action.REPEAT)
                if (step == Step.DUE) {
                    val expected = repeatExpected(history.dropLast(1))
                    if (expected != null) assertEquals(text, expected, action == Action.REPEAT)
                }
                walk(machine.state)
                history.removeAt(history.size - 1)
            }
        }
        walk(State.Idle)
        assertTrue("the rules must not hold only because nothing is repeated", repeats > 100)
    }

    /** Null: allowed but not required (Bluetooth tapped again after an earlier tap ended). */
    private fun repeatExpected(past: List<Step>): Boolean? {
        val tapAt = past.indexOfLast { it.tap }
        if (tapAt < 0 || past[tapAt] != Step.TAP_BT) return false
        val since = past.drop(tapAt + 1)
        val never = setOf(Step.REFUSED, Step.SAYS_BT_UP, Step.SAYS_WIRED, Step.HEADSET_GONE)
        // Whatever ended the request before the phone was reported, ends it for good.
        if (since.any { it in never }) return false
        val firstPhone = since.indexOf(Step.SAYS_PHONE)
        if (firstPhone < 0) return false
        // A delay that ran out while a repeat was planned has used it up.
        val lastAnswer = since.lastOrNull { it == Step.SAYS_PHONE || it == Step.SAYS_BT }
        if (lastAnswer != Step.SAYS_PHONE) return false
        var planned = false
        for (s in since) {
            if ((s == Step.DUE || s == Step.DUE_HELD) && planned) return false
            if (s == Step.SAYS_PHONE) planned = true
            if (s == Step.SAYS_BT) planned = false
        }
        val leave = past.take(tapAt).lastOrNull { it.tap && it != Step.TAP_BT && it != Step.TAP_BT_KEPT } ?: return false
        val answered = since.indexOfFirst { it == Step.SAYS_PHONE || it == Step.SAYS_BT }
        val speakers = since.indices.filter { since[it] == Step.SAYS_SPEAKER }
        if (speakers.any { it > answered || leave != Step.TAP_SPEAKER }) return false
        return if (past.take(tapAt).last { it.tap } == leave) true else null
    }

    private enum class Step(val tap: Boolean = false, val event: (Long) -> Event) {
        TAP_PHONE(true, { Event.Chosen("a", EARPIECE, it) }),
        TAP_SPEAKER(true, { Event.Chosen("a", SPEAKER, it) }),
        TAP_BT(true, { Event.Chosen("a", BLUETOOTH, it) }),
        TAP_BT_KEPT(true, { Event.Chosen("a", BLUETOOTH, it, linkKept = true) }),
        REFUSED(event = { Event.Refused }),
        SAYS_PHONE(event = { Event.Reported("a", EARPIECE, true, false, it) }),
        SAYS_SPEAKER(event = { Event.Reported("a", SPEAKER, true, false, it) }),
        SAYS_WIRED(event = { Event.Reported("a", WIRED_HEADSET, true, false, it) }),
        SAYS_BT(event = { Event.Reported("a", BLUETOOTH, true, false, it) }),
        SAYS_BT_UP(event = { Event.Reported("a", BLUETOOTH, true, true, it) }),
        HEADSET_GONE(event = { Event.Reported("a", EARPIECE, false, false, it) }),
        DUE(event = { Event.RepeatDue("a", true) }),
        DUE_HELD(event = { Event.RepeatDue("a", false) }),
    }

    private companion object {
        const val DEPTH = 5
    }
}
