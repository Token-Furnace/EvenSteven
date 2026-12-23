package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.AudioRoute.BLUETOOTH
import org.evensteven.phone.model.AudioRoute.EARPIECE
import org.evensteven.phone.model.AudioRoute.SPEAKER
import org.evensteven.phone.sip.BluetoothChoiceWatch.Event
import org.evensteven.phone.sip.BluetoothChoiceWatch.State
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothChoiceWatchTest {

    private val watch = BluetoothChoiceWatch()

    private fun tap(route: AudioRoute, at: Long, call: String = "a") = watch.on(Event.Chosen(call, route, at))

    private fun report(route: AudioRoute, at: Long, repeating: Boolean = false, call: String = "a") =
        watch.on(Event.Reported(call, route, repeating, at))

    private fun linkOpens() = watch.on(Event.LinkOpened)

    /** The order seen on the S20: Bluetooth at once, no link, the phone after 5 s. */
    private fun failedSwitch(call: String = "a") {
        tap(BLUETOOTH, 0, call)
        report(BLUETOOTH, 30, call = call)
        report(EARPIECE, 5_040, call = call)
    }

    @Test
    fun theSystemTakingBluetoothBackBeforeTheLinkOpenedIsAFailure() {
        failedSwitch()
        assertEquals(State.Failed("a"), watch.state)
    }

    /** Times from the S20, 23 December: Telecom repeats Bluetooth just before it gives up. */
    @Test
    fun aSecondBluetoothReportAtTheEndIsNoSuccess() {
        tap(BLUETOOTH, 0)
        for (at in listOf(67L, 69L, 5_041L)) report(BLUETOOTH, at)
        assertEquals(State.Failed("a"), report(EARPIECE, 5_076))
    }

    @Test
    fun aSecondTapOnBluetoothKeepsTheFirstRequest() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 67)
        tap(BLUETOOTH, 2_600) // Telecom is on Bluetooth already and reports nothing new
        assertEquals(State.Failed("a"), report(EARPIECE, 5_076))
    }

    @Test
    fun twoQuickTapsThatConnectAreNoFailure() {
        tap(BLUETOOTH, 0)
        tap(BLUETOOTH, 200)
        report(BLUETOOTH, 260)
        linkOpens()
        assertEquals(State.Idle, report(EARPIECE, 30_000))
    }

    @Test
    fun aLinkThatWasOpenBeforeTheChoiceAndIsLostLaterIsNoFailure() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Idle, watch.on(Event.LinkLost(6_000)))
        assertEquals(State.Idle, report(EARPIECE, 6_050))
    }

    @Test
    fun theOldLinkClosingRightAfterTheChoiceDoesNotEndTheWatch() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        watch.on(Event.LinkLost(400))
        assertEquals(State.Failed("a"), report(EARPIECE, 5_040))
    }

    @Test
    fun aFallbackToTheSpeakerInAVideoCallIsAFailureToo() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Failed("a"), report(SPEAKER, 5_040))
    }

    @Test
    fun aFallbackWithoutAnyBluetoothReportCountsOnceNoEchoIsLeft() {
        tap(BLUETOOTH, 0)
        assertEquals(State.Failed("a"), report(EARPIECE, 5_040))
    }

    @Test
    fun aSwitchWithAnOpenLinkIsNoFailureAlsoWhenTheHeadsetIsLostLater() {
        for (lostAt in listOf(3_000L, 30_000L)) {
            tap(BLUETOOTH, 0)
            report(BLUETOOTH, 30)
            assertEquals(State.Idle, linkOpens())
            watch.on(Event.LinkLost(lostAt))
            assertEquals(State.Idle, report(EARPIECE, lostAt + 50))
        }
    }

    @Test
    fun aRouteTheUserPicksWhileWaitingIsNoFailure() {
        for (route in listOf(EARPIECE, SPEAKER)) {
            tap(BLUETOOTH, 0)
            report(BLUETOOTH, 30)
            tap(route, 3_000)
            assertEquals(State.Idle, report(route, 3_050))
        }
    }

    @Test
    fun aCallWithoutAChoiceNeverFails() {
        report(BLUETOOTH, 0)
        assertEquals(State.Idle, report(EARPIECE, 5_000))
    }

    @Test
    fun theLateEchoOfAnEarlierTapIsNoFailure() {
        tap(EARPIECE, 0)
        tap(BLUETOOTH, 300)
        assertEquals(State.Waiting("a", 300), report(EARPIECE, 2_500))
        report(BLUETOOTH, 2_600)
        assertEquals(State.Idle, linkOpens())
    }

    @Test
    fun theAutomaticRepeatIsPartOfTheSameChoice() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Waiting("a", 900), report(EARPIECE, 900, repeating = true))
        report(BLUETOOTH, 1_250)
        assertEquals(State.Failed("a"), report(EARPIECE, 6_250))
    }

    @Test
    fun aDroppedRepeatOrARefusalEndsTheWatch() {
        tap(BLUETOOTH, 0)
        assertEquals(State.Idle, watch.on(Event.RepeatDropped))
        tap(BLUETOOTH, 0)
        assertEquals(State.Idle, watch.on(Event.Refused))
    }

    @Test
    fun anotherCallsReportsDoNotCount() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Waiting("a", 0, answered = true), report(EARPIECE, 5_000, call = "b"))
    }

    @Test
    fun aHeadsetLostLongAfterAChoiceWithoutLinkSignalIsNoFailure() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Idle, report(EARPIECE, 60_000))
    }

    @Test
    fun theFailureEndsWithTimeTheNextChoiceOrAnOpenLink() {
        failedSwitch()
        assertEquals(State.Idle, watch.on(Event.Shown))
        failedSwitch()
        assertEquals(State.Waiting("a", 9_000), tap(BLUETOOTH, 9_000))
        failedSwitch()
        assertEquals(State.Idle, tap(EARPIECE, 9_000))
        failedSwitch()
        assertEquals(State.Idle, linkOpens())
    }
}
