package org.evensteven.phone.telecom

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #895 wiring pin: when Telecom places a call in STATE_SELECT_PHONE_ACCOUNT
 * (two SIMs, no default), EvenSteven must answer the selection instead of
 * sitting on CONNECTING forever. Source-inspection (CellularCallManager needs
 * an Android runtime); mirrors CellularCallCaptureAfterDisconnectTransitionTest.
 */
class CellularSelectPhoneAccountWiringTest {
    private val source: String = listOf(
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        runCatching { source.substringAfter(start).substringBefore(end) }.getOrDefault("")

    private val onCallAddedBody: String
        get() = section("fun onCallAdded(service: InCallService, call: Call) {", "\n    fun onCallRemoved(service")

    private val onStateChangedBody: String
        get() = section("override fun onStateChanged(c: Call, state: Int) {", "override fun onDetailsChanged")

    @Test
    fun onCallAdded_routesSelectPhoneAccountToChooser() {
        assertTrue("onCallAdded must detect STATE_SELECT_PHONE_ACCOUNT",
            onCallAddedBody.contains("STATE_SELECT_PHONE_ACCOUNT") ||
                onCallAddedBody.contains("handleSelectPhoneAccount"))
        assertTrue("onCallAdded must route to chooser/handler",
            onCallAddedBody.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun onStateChanged_routesSelectPhoneAccountToChooser() {
        assertTrue("onStateChanged must detect STATE_SELECT_PHONE_ACCOUNT",
            onStateChangedBody.contains("STATE_SELECT_PHONE_ACCOUNT") ||
                onStateChangedBody.contains("handleSelectPhoneAccount"))
        assertTrue("onStateChanged must route to chooser/handler",
            onStateChangedBody.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun handler_usesChooserAndAnswersSelection() {
        assertTrue("manager must call the pure chooser",
            source.contains("choosePhoneAccount"))
        assertTrue("manager must answer selection on the call",
            source.contains("phoneAccountSelected"))
        assertTrue("manager must consider call-capable phone accounts",
            source.contains("getCallCapablePhoneAccounts"))
        assertTrue("manager must filter to SIM/cellular (exclude SIP/self-managed)",
            source.contains("SipTelecomHelper.ACCOUNT_ID") && source.contains("handleSelectPhoneAccount"))
    }

    @Test
    fun mapPhase_handlesState11Explicitly() {
        val phaseSource = listOf(
            File("telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomCallPhase.kt"),
            File("../telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomCallPhase.kt")
        ).first { it.exists() }.readText()
        assertTrue("mapPhase must mention STATE_SELECT_PHONE_ACCOUNT / 11",
            phaseSource.contains("11") && phaseSource.contains("SELECT_PHONE_ACCOUNT"))
    }
}
