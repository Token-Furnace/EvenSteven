package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #56 slice 5 wiring pins: the actual-route re-sample must fire exactly when a
 * route request leaves for Telecom/engine and when an engine route report is
 * accepted, never on the dropped-report early return.
 *
 * `UnifiedCallCoordinator` has no unit-test harness (it needs Android framework
 * services; no test constructs it), so like CrossTransportCoordinatorOrderingTest
 * the two call sites are pinned on the source: placement only. Execution is
 * trace/clinic-verified; emulator/device proof is owed (toggle speaker/BT
 * during a SIP call, watch the audio_actual log lines + route tile).
 */
class AudioRouteResampleWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    @Test
    fun routeRequest_resamplesActualAfterTelecomAndEngineDispatch() {
        val body = source
            .substringAfter("private fun selectSipAudioRoute(route: AudioRoute) {")
            .substringBefore("\n    fun sendSipDtmf")

        val earlyReturn = body.indexOf("val info = _sipActiveCall.value ?: return")
        val telecom = body.indexOf("switchAudioRoute(route)")
        val engineDispatch = body.indexOf("setAudioRoute(info.callId, route)")
        val resample = body.indexOf("actualRouteProvider.sample()")
        assertTrue("request path must guard on the active call first", earlyReturn >= 0)
        assertTrue("Telecom dispatch missing", telecom >= 0)
        assertTrue("engine dispatch missing", engineDispatch >= 0)
        assertTrue("re-sample missing on the request path", resample >= 0)
        assertTrue(
            "re-sample must follow the Telecom dispatch",
            telecom < resample
        )
        assertTrue(
            "re-sample must follow the engine dispatch",
            engineDispatch < resample
        )
        assertTrue(
            "re-sample must sit before the function ends",
            body.indexOf("\n    }", resample) > resample
        )
    }

    @Test
    fun engineReport_resamplesActualOnlyAfterTheReportWasApplied() {
        val body = source
            .substringAfter("override fun onAudioRouteReported(")
            .substringBefore("\n    override fun onSipLog")

        val droppedReturn = body.indexOf(") ?: return")
        val applied = body.indexOf("_sipSecondaryLeg.value = updated else _sipActiveCall.value = updated")
        val resample = body.indexOf("actualRouteProvider.sample()")
        assertTrue("dropped-report early return missing", droppedReturn >= 0)
        assertTrue("applied assignment missing", applied >= 0)
        assertTrue("re-sample missing on the report path", resample >= 0)
        assertTrue(
            "dropped reports must return before any re-sample",
            droppedReturn < resample
        )
        assertTrue(
            "re-sample must follow the applied state assignment",
            applied < resample
        )
    }
}
