package org.evensteven.phone.ui.incall

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #714 landscape on-hold. The reachability of the deck is now laid out by
 * pinning the controls (#1083) and proved on a device by
 * InCallSmallScreenTest; what stays here are the wiring pins around it.
 */
class InCallLandscapeOnHoldTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val logic: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val cellularManager: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    // ---------------------------------------------------------- pure predicate

    @Test
    fun dtmfBufferAppendsOnlyAfterAcceptedSend() {
        // #749: a refused/failed digit must never appear entered. The buffer
        // append is inside the accepted-send branch, after the coordinator
        // call whose Boolean is the transmission gate.
        assertBefore(
            activity,
            "if (app.callCoordinator.sendDtmf(ch)) {",
            "DtmfBuffer(current.callId, dtmfText).append(ch)",
            "DTMF buffer append must follow the accepted-send gate"
        )
        assertTrue(
            "coordinator sendDtmf must return the SIP send result / cellular gate acceptance",
            coordinator.contains("fun sendDtmf(digit: Char): Boolean")
        )
        assertTrue(
            "SIP branch must propagate the engine send result",
            coordinator.contains("CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)")
        )
        // Checker DISAGREE follow-up: the cellular branch must propagate the
        // manager result, never an unconditional true (the manager refuses
        // on no-primary/callId-mismatch/non-ACTIVE and the tone player can
        // reject the press — all must surface as false).
        assertTrue(
            "CELLULAR branch must propagate the manager send result",
            coordinator.contains("CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(primary.callId, digit)")
        )
        assertFalse(
            "CELLULAR branch must not discard the manager result for an unconditional true",
            coordinator.contains("cellularCallManager.sendDtmf(primary.callId, digit)\n                true")
        )
        assertTrue(
            "CellularCallManager.sendDtmf must report every refusal as false",
            cellularManager.contains("fun sendDtmf(callId: String, digit: Char): Boolean") &&
                cellularManager.contains("return dtmf.send(target, digit)")
        )
    }

    @Test
    fun autoHideTimingAndSuppressionUnchanged() {
        assertTrue(logic.contains("const val CONTROLS_AUTO_HIDE_MS: Long = 4_000L"))
        assertTrue(screen.contains("delay(CONTROLS_AUTO_HIDE_MS)"))
        assertTrue(screen.contains("InCallLogic.autoHideSuppressedByMode(keypadVisible, call.isOnHold)"))
    }
}
