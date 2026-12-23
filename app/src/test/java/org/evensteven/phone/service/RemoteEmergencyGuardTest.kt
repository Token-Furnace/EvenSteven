package org.evensteven.phone.service

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.RoutingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #489 P5: API-originated emergency dials are refused at call placement,
 * while touch-originated emergency dials keep today's emergency routing.
 *
 * No usable UnifiedCallCoordinator harness exists in this module (no
 * coordinator unit tests, and constructing it needs Android framework
 * services), so the refusal decision is the pure
 * [shouldRefuseLabEmergency] that `placeCall` delegates to.
 */
class RemoteEmergencyGuardTest {

    private val emergencyNumbers = setOf("911", "112", "999")
    private val detector: (String) -> Boolean = { it in emergencyNumbers }

    @Test
    fun remoteEmergencyIsRefused() {
        assertTrue(shouldRefuseLabEmergency("911", labOriginated = true, isEmergency = detector))
        assertTrue(shouldRefuseLabEmergency("112", labOriginated = true, isEmergency = detector))
    }

    @Test
    fun remoteNonEmergencyIsAllowed() {
        assertFalse(
            shouldRefuseLabEmergency("5551234", labOriginated = true, isEmergency = detector)
        )
    }

    @Test
    fun remoteDetectionUsesRoutingNormalization() {
        val seen = mutableListOf<String>()
        val refused = shouldRefuseLabEmergency(
            number = " tel:\u200E٩١١;123 ",
            labOriginated = true
        ) { candidate ->
            seen += candidate
            detector(candidate)
        }
        assertTrue(refused)
        assertEquals(listOf("911"), seen)
    }

    @Test
    fun remoteSipUriEmergencyIsRefused() {
        assertTrue(
            shouldRefuseLabEmergency("sip:112@pbx.example", labOriginated = true, isEmergency = detector)
        )
    }

    @Test
    fun remoteBlankNumberIsNotEmergency() {
        var consulted = false
        val refused = shouldRefuseLabEmergency("   ", labOriginated = true) {
            consulted = true
            true
        }
        assertFalse(refused)
        assertFalse(consulted)
    }

    @Test
    fun remoteEmergencyLikeButDetectorSaysNoIsAllowed() {
        assertFalse(
            shouldRefuseLabEmergency("911", labOriginated = true) { false }
        )
    }

    @Test
    fun touchEmergencyIsNotRefusedAndSkipsDetector() {
        var consulted = false
        val refused = shouldRefuseLabEmergency("911", labOriginated = false) {
            consulted = true
            true
        }
        assertFalse(refused)
        assertFalse(consulted)
    }

    @Test
    fun touchEmergencyRoutingDecisionIsUnchanged() {
        val lines = AvailableLinesSnapshot(sims = emptyList(), sips = emptyList())
        val emergencyDetector = EmergencyNumberDetector { it == "911" }

        assertFalse(
            shouldRefuseLabEmergency("911", labOriginated = false) {
                emergencyDetector.isEmergencyNumber(it)
            }
        )

        val routed = CallRouter.route(
            rawNumber = "911",
            requestedLine = null,
            lines = lines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = emergencyDetector
        )
        val decision = (routed as RouteResult.Proceed).decision
        assertTrue(decision is RouteDecision.PlaceEmergencyCellular)
        assertEquals("911", (decision as RouteDecision.PlaceEmergencyCellular).number)
    }
}
