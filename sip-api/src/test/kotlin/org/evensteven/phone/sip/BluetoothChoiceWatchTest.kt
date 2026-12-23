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

    private fun engine(route: AudioRoute?, call: String = "a") = watch.on(Event.Confirmed(call, route))

    /** The order seen on the S20: Bluetooth at once, no confirmation, the phone after 5 s. */
    private fun failedSwitch(call: String = "a") {
        tap(BLUETOOTH, 0, call)
        report(BLUETOOTH, 30, call = call)
        engine(null, call)
        report(EARPIECE, 5_040, call = call)
        engine(EARPIECE, call)
    }

    @Test
    fun theSystemTakingBluetoothBackBeforeTheEngineConfirmedItIsAFailure() {
        failedSwitch()
        assertEquals(State.Failed("a"), watch.state)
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
    fun aConfirmedSwitchIsNoFailureAlsoWhenTheHeadsetIsLostLater() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Idle, engine(BLUETOOTH))
        assertEquals(State.Idle, report(EARPIECE, 3_000))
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
        assertEquals(State.Idle, engine(BLUETOOTH))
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
        engine(BLUETOOTH, call = "b")
        assertEquals(State.Waiting("a", 0, answered = true), report(EARPIECE, 5_000, call = "b"))
    }

    @Test
    fun aHeadsetLostLongAfterAnUnconfirmedChoiceIsNoFailure() {
        tap(BLUETOOTH, 0)
        report(BLUETOOTH, 30)
        assertEquals(State.Idle, report(EARPIECE, 60_000))
    }

    @Test
    fun theFailureEndsWithTimeTheNextChoiceOrAConfirmation() {
        failedSwitch()
        assertEquals(State.Idle, watch.on(Event.Shown))
        failedSwitch()
        assertEquals(State.Waiting("a", 9_000), tap(BLUETOOTH, 9_000))
        failedSwitch()
        assertEquals(State.Idle, tap(EARPIECE, 9_000))
        failedSwitch()
        assertEquals(State.Idle, engine(BLUETOOTH))
    }
}
