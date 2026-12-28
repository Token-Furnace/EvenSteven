package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #3 failing-first pins: the ringing-call notification gets a group key of its
 * own so Android does not stack it with the app's other notices ("SIP Online"
 * etc.) when full-screen access is off or Do Not Disturb keeps the screen dark.
 * RED on base (no setGroup) -> GREEN with the fix.
 */
class IncomingCallGroupTest {

    private val sipService: String = listOf(
        File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
        File("app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt")
    ).first { it.exists() }.readText()

    private val cellular: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    @Test
    fun sipRingingNotificationHasOwnGroupKey() {
        assertTrue(
            "the SDK 31+ ringing notification builder must set its own group",
            sipService.contains(".setGroup(GROUP_INCOMING_CALL)")
        )
        assertTrue(
            "the compat fallback ringing builder must set the same group",
            sipService.indexOf(".setGroup(GROUP_INCOMING_CALL)") >= 0 &&
                sipService.indexOf(".setGroup(GROUP_INCOMING_CALL)", sipService.indexOf(".setGroup(GROUP_INCOMING_CALL)") + 1) >= 0
        )
        assertTrue(
            "the group key constant must be defined",
            sipService.contains("GROUP_INCOMING_CALL = ")
        )
    }

    @Test
    fun cellularRingingNotificationHasOwnGroupKey() {
        assertTrue(
            "the cellular ringing builder must set its own group when incoming",
            cellular.contains("setGroup(GROUP_CELL_INCOMING)")
        )
        assertTrue(
            "the cellular compat fallback must set the group when incoming",
            cellular.indexOf("fallbackBuilder.setGroup(GROUP_CELL_INCOMING)") >= 0
        )
        assertTrue(
            "the cellular group key constant must be defined",
            cellular.contains("GROUP_CELL_INCOMING = ")
        )
    }

    @Test
    fun groupKeysAreDistinctPerTransport() {
        assertTrue(
            "SIP group key value",
            sipService.contains("evensteven_ringing_call")
        )
        assertTrue(
            "cellular group key value distinct",
            cellular.contains("evensteven_ringing_cellular")
        )
    }
}
