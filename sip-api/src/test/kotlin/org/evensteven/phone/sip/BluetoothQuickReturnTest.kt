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
import org.junit.Assert.fail
import org.junit.Test

class BluetoothQuickReturnTest {

    private val quick = BluetoothQuickReturn()

    private fun tap(route: AudioRoute, at: Long, linkKept: Boolean = false, call: String = "a") =
        quick.on(Event.Chosen(call, route, at, linkKept))

    private fun report(
        route: AudioRoute,
        at: Long,
        headset: Boolean = true,
        call: String = "a"
    ) = quick.on(Event.Reported(call, route, headset, at))

    /** Phone, then Bluetooth, and Telecom's first answer. */
    private fun quickReturn(phoneAt: Long = 1_000, bluetoothAt: Long = 1_200) {
        tap(EARPIECE, phoneAt)
        tap(BLUETOOTH, bluetoothAt)
        report(BLUETOOTH, bluetoothAt + 5)
    }

    private fun due(call: String? = "a", active: Boolean = true) = quick.on(Event.RepeatDue(call, active))

    @Test
    fun repeatsOnceWhenTelecomFallsBackToThePhone() {
        // Reports of a stuck S20 return, handled late because the main thread was busy: the echo
        // of the first tap, Bluetooth twice (naming the headset: the old link), then the phone.
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_300)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 2_690))
        report(BLUETOOTH, 2_920)
        report(BLUETOOTH, 3_470)
        assertEquals(Action.START_DELAY, report(EARPIECE, 3_480))
        assertEquals("already planned", Action.KEEP, report(EARPIECE, 3_490))
        assertEquals(Action.REPEAT, due())
        report(BLUETOOTH, 3_800)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 3_900))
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
        report(BLUETOOTH, 1_410)
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_500))
    }

    @Test
    fun theLatePhoneReportOfTheFirstTapDoesNotUseUpTheRepeat() {
        tap(EARPIECE, 1_000)
        tap(BLUETOOTH, 1_200)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_210))
        report(BLUETOOTH, 1_600) // more than the repeat delay later
        assertEquals("the real fallback", Action.START_DELAY, report(EARPIECE, 1_700))
        assertEquals(Action.REPEAT, due())
    }

    @Test
    fun bluetoothTappedTwiceIsStillRepaired() {
        quickReturn()
        tap(BLUETOOTH, 1_300)
        assertEquals("no second Bluetooth report", Action.START_DELAY, report(EARPIECE, 1_400))
        tap(BLUETOOTH, 1_500) // the user is faster than the planned repeat
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_600))
        assertEquals(Action.REPEAT, due())
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_700))
    }

    @Test
    fun phoneIsObeyedWhenTheHeadsetWasNotReleasedYet() {
        quickReturn()
        tap(EARPIECE, 1_300)
        tap(BLUETOOTH, 1_400, linkKept = true)
        report(BLUETOOTH, 1_410)
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_500))
    }

    @Test
    fun aSecondBluetoothTapDoesNotForgetThatTheLinkWasKept() {
        for (left in listOf(SPEAKER, EARPIECE)) {
            tap(left, 1_000)
            tap(BLUETOOTH, 1_100, linkKept = true)
            report(BLUETOOTH, 1_110)
            tap(BLUETOOTH, 1_300)
            assertEquals("$left first", Action.STOP_DELAY, report(EARPIECE, 1_400))
            assertEquals(Action.STOP_DELAY, due())
        }
    }

    @Test
    fun aHeadsetThatComesBackByItselfStopsThePlannedRepeat() {
        quickReturn()
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_300))
        assertEquals(Action.STOP_DELAY, report(BLUETOOTH, 1_400))
        assertEquals(Action.STOP_DELAY, due())
    }

    @Test
    fun onlyInTheShortWindows() {
        val window = BluetoothQuickReturn.OLD_LINK_WINDOW_MS
        for ((gap, action) in listOf(window to Action.START_DELAY, window + 1 to Action.STOP_DELAY)) {
            tap(EARPIECE, 1_000)
            tap(BLUETOOTH, 1_000 + gap)
            report(BLUETOOTH, 1_005 + gap)
            assertEquals(action, report(EARPIECE, 1_010 + gap))
        }
        val fallback = BluetoothQuickReturn.FALLBACK_WINDOW_MS
        for ((wait, action) in listOf(fallback to Action.START_DELAY, fallback + 1 to Action.STOP_DELAY)) {
            quickReturn(bluetoothAt = 1_500)
            assertEquals(action, report(EARPIECE, 1_500 + wait))
        }
    }

    @Test
    fun notForAnotherCall() {
        quickReturn()
        assertEquals(Action.STOP_DELAY, report(EARPIECE, 1_300, call = "b"))
        assertEquals(Action.START_DELAY, report(EARPIECE, 1_310))
        assertEquals("swapped", Action.STOP_DELAY, due(call = "b"))
        tap(EARPIECE, 1_400)
        tap(BLUETOOTH, 1_500, call = "b")
        report(BLUETOOTH, 1_510, call = "b")
        assertEquals("the leave belonged to call a", Action.STOP_DELAY, report(EARPIECE, 1_600, call = "b"))
        quickReturn(2_000, 2_100)
        assertEquals(Action.START_DELAY, report(EARPIECE, 2_200))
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
        fun walk(delayRunning: Boolean) {
            if (history.size == DEPTH) return
            for (step in STEPS) {
                val machine = BluetoothQuickReturn()
                history.forEachIndexed { i, s -> machine.on(s.event(10L * i)) }
                val action = machine.on(step.event(10L * history.size))
                val expected = if (step == Step.DUE) repeatExpected(history) else false
                val running = when (action) {
                    Action.START_DELAY -> true
                    Action.KEEP -> delayRunning
                    Action.STOP_DELAY, Action.REPEAT -> false
                }
                history.add(step)
                if (action == Action.REPEAT) repeats++
                if (expected != null && expected != (action == Action.REPEAT)) {
                    fail("repeat expected $expected, got $action: $history")
                }
                if (running != (machine.state is State.Planned)) fail("delay runs $running: $history")
                walk(running)
                history.removeAt(history.size - 1)
            }
        }
        walk(delayRunning = false)
        assertTrue("the rules must not hold only because nothing is repeated", repeats > 100)
    }

    /** Null: not judged here (Bluetooth tapped again without leaving it in between). */
    private fun repeatExpected(past: List<Step>): Boolean? {
        val tapAt = past.indexOfLast { it.tap }
        if (tapAt < 0 || past[tapAt] != Step.TAP_BT) return false
        val leave = past.take(tapAt).lastOrNull { it == Step.TAP_PHONE || it == Step.TAP_SPEAKER } ?: return false
        val since = past.drop(tapAt + 1)
        // The user was told no, lost the headset, or somebody plugged in a cable.
        if (since.any { it in ENDS_REQUEST }) return false
        if (Step.SAYS_PHONE !in since) return false
        // Tapped again: Telecom may have answered the first Bluetooth tap already,
        // so a report of the phone need not be the echo of the leave.
        val sinceLeave = past.take(tapAt).takeLastWhile { it != Step.TAP_PHONE && it != Step.TAP_SPEAKER }
        if (Step.TAP_BT_KEPT in sinceLeave && Step.REFUSED !in sinceLeave) return false
        if (sinceLeave.any { it.tap }) return null
        // Telecom's answer to this tap: the first report that is not the echo of the leave.
        val echo = if (leave == Step.TAP_PHONE) Step.SAYS_PHONE else Step.SAYS_SPEAKER
        val answer = since.indexOfFirst { it.report && it != echo }
        if (answer < 0) return false
        val fromAnswer = since.drop(answer)
        if (Step.SAYS_SPEAKER in fromAnswer) return false // somebody's choice
        // The phone has the last word, and no delay ran out since it was first said.
        val fallback = fromAnswer.lastIndexOf(Step.SAYS_BT) + 1
        if (Step.SAYS_PHONE !in fromAnswer.drop(fallback)) return false
        val runOut = fromAnswer.indices.any { i ->
            fromAnswer[i].isDue && fromAnswer.take(i).lastOrNull { it.report } == Step.SAYS_PHONE
        }
        if (runOut) return false
        return true
    }

    private enum class Step(val tap: Boolean = false, val event: (Long) -> Event) {
        TAP_PHONE(true, { Event.Chosen("a", EARPIECE, it) }),
        TAP_SPEAKER(true, { Event.Chosen("a", SPEAKER, it) }),
        TAP_BT(true, { Event.Chosen("a", BLUETOOTH, it) }),
        TAP_BT_KEPT(true, { Event.Chosen("a", BLUETOOTH, it, linkKept = true) }),
        REFUSED(event = { Event.Refused }),
        SAYS_PHONE(event = { Event.Reported("a", EARPIECE, true, it) }),
        SAYS_SPEAKER(event = { Event.Reported("a", SPEAKER, true, it) }),
        SAYS_WIRED(event = { Event.Reported("a", WIRED_HEADSET, true, it) }),
        SAYS_BT(event = { Event.Reported("a", BLUETOOTH, true, it) }),
        HEADSET_GONE(event = { Event.Reported("a", EARPIECE, false, it) }),
        DUE(event = { Event.RepeatDue("a", true) }),
        DUE_HELD(event = { Event.RepeatDue("a", false) });

        val isDue get() = this == DUE || this == DUE_HELD
        val report get() = name.startsWith("SAYS") || this == HEADSET_GONE
    }

    private companion object {
        const val DEPTH = 6
        val STEPS = Step.values()
        val ENDS_REQUEST = setOf(Step.REFUSED, Step.SAYS_WIRED, Step.HEADSET_GONE)
    }
}
