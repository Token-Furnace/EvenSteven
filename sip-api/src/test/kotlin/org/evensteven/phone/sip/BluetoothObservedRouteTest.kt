package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1357/#1460: Android 11 must not call a dead headset link "Bluetooth". */
class BluetoothObservedRouteTest {
    private fun observed(requestOnly: Boolean, applied: Boolean, flag: Boolean, link: Boolean) =
        BluetoothAudioRoutePolicy.observedOnBluetooth(requestOnly, applied, flag, link)

    @Test fun android11RequestWithoutLinkIsNotBluetooth() = assertFalse(observed(true, true, true, false))

    @Test fun android11RequestWithLinkIsBluetooth() = assertTrue(observed(true, true, true, true))

    @Test fun android11NonBluetoothRouteStillSeesAStuckFlag() = assertTrue(observed(true, false, true, false))

    @Test fun newerAndroidKeepsItsOwnAnswer() = assertTrue(observed(false, true, true, false))
}
