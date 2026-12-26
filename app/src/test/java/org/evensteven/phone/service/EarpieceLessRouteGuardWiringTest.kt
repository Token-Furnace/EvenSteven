package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1165 wiring pins (source-order style of BluetoothPreselectWiringTest):
 * on a device with no earpiece playback, Telecom's default EARPIECE
 * route must never enter the offered set, the request state, or the
 * engine dispatch — otherwise the tile sticks on "Phone" while sound
 * stays on the loudspeaker (S20-class repro on the earpiece-less
 * emulator). Pins fail loudly if the coordinator guard, the offered-set
 * clamp, or the engine/Telecom fabrication removal regresses.
 */
class EarpieceLessRouteGuardWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val engine: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    @Test
    fun telecomEarpieceEcho_skippedWhenEngineOffersNoEarpiece() {
        val updateFn = body(
            coordinator,
            "fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {",
            "\n    /**\n     * #831 dedupe input:"
        )
        assertTrue(
            "the dispatch-skip guard for unoffered EARPIECE must exist",
            updateFn.contains("audio_route_dispatch_skip wanted=EARPIECE")
        )
        assertBefore(
            updateFn,
            "audio_route_dispatch_skip wanted=EARPIECE",
            "engine?.setAudioRoute(info.callId, current)",
            "the skip must return before the engine dispatch"
        )
        assertTrue(
            "the unoffered-EARPIECE clamp must exist on the offered set",
            updateFn.contains("(available + engRoutes) - AudioRoute.EARPIECE")
        )
    }

    @Test
    fun engineAndTelecom_neverFabricateEarpieceFromEmptyLists() {
        assertFalse(
            "engine must not fabricate EARPIECE from an empty device list",
            engine.contains(".ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }")
        )
        val cellular = listOf(
            File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
            File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
        ).first { it.exists() }.readText()
        assertFalse(
            "cellular mask fallback must not fabricate EARPIECE",
            cellular.contains(".ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }")
        )
    }
}
