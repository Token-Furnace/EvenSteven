package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #3 corrected pins (independent finding 08392de5: whole-file string replay
 * false-passed - compat alone satisfied both transports and deleting the SDK
 * call or inverting isIncoming stayed green). Scoped per-builder sections:
 * incoming ringing builders (SDK and compat, SIP and cellular) must wire the
 * own group key guarded by incoming; ongoing builders must not. Mutation
 * controls fail individually; corrected implementation passes.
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

    private fun between(src: String, start: String, end: String): String {
        val from = src.indexOf(start)
        assertTrue("missing start $start", from >= 0)
        val to = src.indexOf(end, from + start.length)
        assertTrue("missing end $end", to > from)
        return src.substring(from, to)
    }

    private fun sipIncomingFn(): String = between(sipService, "fun showIncomingCallNotification", "fun showOngoingCallNotification")
    private fun sipOngoingFn(): String = between(sipService, "fun showOngoingCallNotification", "fun showMissedCallNotification")

    private fun cellularPostFn(): String = cellular.substringAfter("private fun postCellularNotification")

    @Test
    fun sipSdkIncomingBuilderWiresOwnGroup() {
        val incoming = sipIncomingFn()
        val sdk = between(incoming, "val notif = Notification.Builder", ".build()")
        assertTrue("SDK SIP incoming chain must setGroup its own group", sdk.contains(".setGroup(GROUP_INCOMING_CALL)"))
        assertTrue("SDK SIP incoming keeps CATEGORY_CALL", sdk.contains(".setCategory(Notification.CATEGORY_CALL)"))
    }

    @Test
    fun sipCompatIncomingBuilderWiresOwnGroup() {
        val incoming = sipIncomingFn()
        val compat = between(incoming, "val fallback = NotificationCompat.Builder", ".build()")
        assertTrue("compat SIP incoming fallback must setGroup its own group", compat.contains(".setGroup(GROUP_INCOMING_CALL)"))
    }

    @Test
    fun sipOngoingBuildersNeverWireRingingGroup() {
        val ongoing = sipOngoingFn()
        val sdkOngoing = between(ongoing, "val callStyleNotif = Notification.Builder", ".build()")
        assertFalse("SDK SIP ongoing must not setGroup the ringing group", sdkOngoing.contains("setGroup"))
        val compatOngoing = between(ongoing, "val fallback = NotificationCompat.Builder", ".build()")
        assertFalse("compat SIP ongoing must not setGroup the ringing group", compatOngoing.contains("setGroup"))
    }

    @Test
    fun cellularSdkIncomingBuilderWiresOwnGroupGuardedByIncoming() {
        val post = cellularPostFn()
        val sdk = between(post, "val builder = Notification.Builder", "val posted")
        assertTrue(
            "cellular SDK incoming guard must arm setGroup exactly for incoming",
            sdk.contains(".apply { if (isIncoming) setGroup(GROUP_CELL_INCOMING) }")
        )
        assertFalse("cellular SDK ongoing else must not setGroup", sdk.substringAfter("} else {").contains("setGroup"))
    }

    @Test
    fun cellularCompatIncomingFallbackWiresOwnGroupInsideIncomingBlock() {
        val post = cellularPostFn()
        val compat = between(post, "val fallbackBuilder = NotificationCompat.Builder", "fallbackBuilder.setPublicVersion")
        val incomingBlock = between(compat, "if (isIncoming) {", "} else {")
        assertTrue(
            "cellular compat incoming block must setGroup own group before actions",
            incomingBlock.contains("fallbackBuilder.setGroup(GROUP_CELL_INCOMING)")
        )
        assertTrue(
            "group set before answer action in the incoming block",
            incomingBlock.indexOf("fallbackBuilder.setGroup(GROUP_CELL_INCOMING)") <
                incomingBlock.indexOf("fallbackBuilder.addAction(0, context.getString(R.string.notif_answer)")
        )
        val elseBlock = compat.substringAfter("} else {")
        assertFalse("cellular compat ongoing else must not setGroup", elseBlock.contains("setGroup"))
    }

    @Test
    fun groupConstantsOwnPerTransport() {
        assertTrue(sipService.contains("GROUP_INCOMING_CALL = \"evensteven_ringing_call\""))
        assertTrue(cellular.contains("GROUP_CELL_INCOMING = \"evensteven_ringing_cellular\""))
        assertFalse(sipService.contains("evensteven_ringing_cellular"))
        assertFalse(cellular.contains("evensteven_ringing_call"))
    }
}
