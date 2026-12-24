package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app never ends an emergency call by itself, however long it is silent.
 * The coordinator needs an Android runtime, so its wiring is pinned by source.
 */
class EmergencyCallNeverAutoEndedTest {

    private val detector: (String) -> Boolean = { it in setOf("911", "112") }

    private fun call(number: String, isIncoming: Boolean = false) = UnifiedCallInfo(
        callId = "c1",
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("a1"),
        lineLabel = "Office",
        remoteNumber = number,
        remoteName = number,
        isIncoming = isIncoming,
        phase = CallPhase.ACTIVE,
    )

    @Test
    fun emergencyCallsAreKept() {
        for (number in listOf("911", "112", "sip:911@pbx.example", "sip:911,1@pbx.example", "tel:112")) {
            assertFalse(number, mayAppEndCall(call(number), detector))
        }
        assertFalse(mayAppEndCall(call("911", isIncoming = true), detector))
    }

    @Test
    fun ordinaryCallsStillEndWhenTheConnectionIsLost() {
        for (number in listOf("sip:200@pbx.example", "+14165550100", "sip:alice@pbx.example", "", "sip:office911@pbx.example")) {
            assertTrue(number, mayAppEndCall(call(number), detector))
        }
    }

    @Test
    fun everyAutomaticEndAsksFirst() {
        val file = "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
        val source = listOf(File(file), File("app/$file")).first { it.isFile }.readText()
        fun body(from: String, to: String) = source.substringAfter(from).substringBefore(to)

        assertEquals(1, Regex("""(?<!fun )onSipMediaConnectionLost\(""").findAll(source).count())
        assertTrue(
            body("MediaHealthState.CONFIRMED_CONNECTION_LOSS -> {", "onSipMediaConnectionLost(info)")
                .trim() == "if (mayAppEndCall(info)) {"
        )
        assertTrue(
            body("fun onSocksTurnRelayMediaFailed(", "terminateRelayCallsOnFailure(").contains("!mayAppEndCall(it)")
        )
        val cancel = body("ActionKind.CANCEL_SIP_OUTGOING -> {", "val autoResumeOnPrimaryEnd")
        assertTrue(cancel.contains("mayAppEndCall(active)") && cancel.contains("mayAppEndCall(secondary)"))
        val initBody = body("private fun initiateSipOutgoing(", "val key = if (emergency)")
        assertTrue(initBody.contains("updateEngineSilenceHangup(eng, dialing = number)"))
        val keyBlock = body("val key = if (emergency)", "if (key == null)")
        assertTrue(initBody.contains("val onCreated: (String) -> Unit"))
        assertTrue(keyBlock.contains("eng.makeEmergencyCall("))
        assertTrue(keyBlock.contains("allowUnencrypted = cfg.emergencyAllowUnencrypted"))
        assertTrue(keyBlock.contains("allowPathSkip = cfg.emergencyAllowPathSkip"))
        assertTrue(keyBlock.contains("eng.makeCall(account.id, number, canVideo, onCreated)"))
        assertFalse(source.contains("if (emergency) eng::makeEmergencyCall else eng::makeCall"))
        assertTrue(body("private fun startMediaWatchdog(", "scope.launch").contains("updateEngineSilenceHangup(it)"))
        // The global timer is recomputed when legs connect, clear, or promote:
        // an emergency leg ending must not leave it off for an ordinary survivor.
        val connected = body("override fun onSipCallConnected(", "publishNoFinalResponseClass(")
        assertTrue(connected.contains("_sipSecondaryLeg.value = updated"))
        assertTrue(connected.contains("updateEngineSilenceHangup(it)"))
        val cleared = body("private fun clearSipActiveCall(", "// #834 captions: one pipeline per call")
        assertTrue(Regex("updateEngineSilenceHangup\\(it\\)").findAll(cleared).count() >= 3)
        assertTrue(cleared.contains("startMediaWatchdog(promoted.callId)"))
    }

    @Test
    fun emergencyCallSkipsTheLinesMediaRequirements() {
        val path = "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"
        val engine = listOf(File(path), File("../$path")).first { it.isFile }.readText()
        for (skip in listOf(
            "if (!(emergencyDialing && emergencyAllowUnencrypted) && meta.mediaEncryptionMandatory",
            "val requiredMode = if (emergencyDialing && emergencyAllowUnencrypted) {",
            "!(emergencyDialing && emergencyAllowUnencrypted)) 0 else 1",
            "if (!(emergencyDialing && emergencyAllowPathSkip) && accountId !in socksTurnBindings",
        )) assertTrue(skip, engine.contains(skip))
        val file = "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
        val source = listOf(File(file), File("app/$file")).first { it.isFile }.readText()
        assertFalse(source.contains("if (emergency) eng::makeEmergencyCall else eng::makeCall"))
        assertTrue(source.contains("allowUnencrypted = cfg.emergencyAllowUnencrypted"))
        assertTrue(source.contains("allowPathSkip = cfg.emergencyAllowPathSkip"))
        assertTrue(source.contains("val onCreated: (String) -> Unit"))
    }

    private fun sim() = CallLineId.Sim(
        packageName = "com.android.phone",
        componentClassName = "com.android.phone.SimpleAccount",
        handleId = "sim1",
        userId = 0
    )

    @Test
    fun emergencyRetryLineOnlyFromSipToADifferentFailLine() {
        val sip = CallLineId.Sip("a1")
        val otherSip = CallLineId.Sip("a2")
        val simLine = sim()

        assertEquals(otherSip, emergencyRetryLine(true, false, sip, otherSip, false))
        assertNull(emergencyRetryLine(true, false, sip, sip, false))
        assertNull(emergencyRetryLine(true, false, sip, null, false))
        assertNull(emergencyRetryLine(true, false, simLine, otherSip, false))
        assertNull(emergencyRetryLine(true, false, sip, otherSip, true))
        assertNull(emergencyRetryLine(true, true, sip, otherSip, false))
        assertNull(emergencyRetryLine(false, false, sip, otherSip, false))
    }

    @Test
    fun mayRetryEmergencyAfterEndOnlyForNeverConnectedOutgoingNonLocalSip() {
        val sip = CallLineId.Sip("a1")
        val otherSip = CallLineId.Sip("a2")
        val simLine = sim()

        assertTrue(mayRetryEmergencyAfterEnd(true, true, false, true, sip, otherSip, false))
        assertFalse(mayRetryEmergencyAfterEnd(true, true, true, true, sip, otherSip, false))
        assertFalse(mayRetryEmergencyAfterEnd(false, true, false, true, sip, otherSip, false))
        assertFalse(mayRetryEmergencyAfterEnd(true, true, false, false, sip, otherSip, false))
        assertFalse(mayRetryEmergencyAfterEnd(true, false, false, true, sip, otherSip, false))
        assertFalse(mayRetryEmergencyAfterEnd(true, true, false, true, sip, sip, false))
        assertFalse(mayRetryEmergencyAfterEnd(true, true, false, true, sip, otherSip, true))
        assertFalse(mayRetryEmergencyAfterEnd(true, true, false, true, simLine, otherSip, false))
    }
}
