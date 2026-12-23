package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothQuickReturnTest {

    private val quick = BluetoothQuickReturn()

    private fun report(
        route: AudioRoute,
        at: Long,
        headset: Boolean = true,
        linkUp: Boolean = false,
        call: String = "a"
    ) = quick.onRouteReported(call, route, headset, linkUp, at)

    private fun tapPhoneThenBluetooth(gap: Long = 500) {
        quick.onRouteChosen("a", AudioRoute.EARPIECE, 1_000)
        quick.onRouteChosen("a", AudioRoute.BLUETOOTH, 1_000 + gap)
    }

    @Test
    fun repeatsOnceWhenTelecomFallsBackToThePhone() {
        // Report order of the stuck S20 return: Bluetooth twice without a link, then the phone.
        tapPhoneThenBluetooth()
        assertFalse(report(AudioRoute.BLUETOOTH, 1_510))
        assertFalse(report(AudioRoute.BLUETOOTH, 1_570))
        assertTrue(report(AudioRoute.EARPIECE, 1_580))
        assertFalse("already planned", report(AudioRoute.EARPIECE, 1_590))
        assertTrue(quick.takeRepeat("a", callActive = true))
        assertFalse(quick.takeRepeat("a", callActive = true))
        assertFalse("one repeat only", report(AudioRoute.EARPIECE, 1_900))
    }

    @Test
    fun alsoAfterSpeaker() {
        quick.onRouteChosen("a", AudioRoute.SPEAKER, 1_000)
        quick.onRouteChosen("a", AudioRoute.BLUETOOTH, 1_200)
        assertTrue(report(AudioRoute.EARPIECE, 1_300))
    }

    @Test
    fun aLaterChoiceOfPhoneOrSpeakerWins() {
        for (choice in listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)) {
            tapPhoneThenBluetooth()
            assertTrue(report(AudioRoute.EARPIECE, 1_600))
            quick.onRouteChosen("a", choice, 1_700)
            assertFalse(quick.takeRepeat("a", callActive = true))
            assertFalse(report(AudioRoute.EARPIECE, 1_800))
        }
    }

    @Test
    fun thePhoneIsObeyedOnceTheNewLinkWasUp() {
        tapPhoneThenBluetooth()
        assertFalse(report(AudioRoute.BLUETOOTH, 1_600, linkUp = true))
        assertFalse(report(AudioRoute.EARPIECE, 1_700))
    }

    @Test
    fun anOldPhoneReportPlansNothingThatSurvivesTheBluetoothReport() {
        tapPhoneThenBluetooth()
        assertTrue(report(AudioRoute.EARPIECE, 1_510)) // echo of the first tap
        assertFalse(report(AudioRoute.BLUETOOTH, 1_520))
        assertFalse(quick.repeatPending)
        assertTrue("the real fallback still counts", report(AudioRoute.EARPIECE, 1_600))
    }

    @Test
    fun aReportedSpeakerOrWiredHeadsetIsSomebodysChoice() {
        for (route in listOf(AudioRoute.SPEAKER, AudioRoute.WIRED_HEADSET)) {
            tapPhoneThenBluetooth()
            assertTrue(report(AudioRoute.EARPIECE, 1_600))
            assertFalse(report(route, 1_650))
            assertFalse(quick.takeRepeat("a", callActive = true))
        }
    }

    @Test
    fun aHeadsetThatLeftIsNotAskedAgain() {
        tapPhoneThenBluetooth()
        assertFalse(report(AudioRoute.EARPIECE, 1_600, headset = false))
        tapPhoneThenBluetooth()
        assertTrue(report(AudioRoute.EARPIECE, 1_600))
        assertFalse(report(AudioRoute.EARPIECE, 1_700, headset = false))
        assertFalse(quick.takeRepeat("a", callActive = true))
    }

    @Test
    fun notForAHeldEndedOrOtherCall() {
        tapPhoneThenBluetooth()
        assertTrue(report(AudioRoute.EARPIECE, 1_600))
        assertFalse(quick.takeRepeat("a", callActive = false))
        tapPhoneThenBluetooth()
        assertTrue(report(AudioRoute.EARPIECE, 1_600))
        assertFalse(quick.takeRepeat(null, callActive = false))
        tapPhoneThenBluetooth()
        assertFalse(report(AudioRoute.EARPIECE, 1_600, call = "b"))
        quick.onRouteChosen("b", AudioRoute.BLUETOOTH, 1_700)
        assertFalse("the leave belonged to call a", report(AudioRoute.EARPIECE, 1_800, call = "b"))
    }

    @Test
    fun onlyInTheShortWindow() {
        quick.onRouteChosen("a", AudioRoute.BLUETOOTH, 1_000)
        assertFalse("never left the headset", report(AudioRoute.EARPIECE, 1_100))
        quick.onRouteChosen("a", AudioRoute.EARPIECE, 1_200)
        quick.onRouteChosen("a", AudioRoute.BLUETOOTH, 1_300, linkKept = true)
        assertFalse("the link was never released", report(AudioRoute.EARPIECE, 1_400))
        tapPhoneThenBluetooth(gap = BluetoothQuickReturn.OLD_LINK_WINDOW_MS + 1)
        assertFalse(report(AudioRoute.EARPIECE, 3_100))
        tapPhoneThenBluetooth()
        assertFalse(report(AudioRoute.EARPIECE, 1_501 + BluetoothQuickReturn.FALLBACK_WINDOW_MS))
    }
}
