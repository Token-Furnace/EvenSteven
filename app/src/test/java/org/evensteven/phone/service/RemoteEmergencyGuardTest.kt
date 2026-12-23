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
 * [shouldRefuseRemoteEmergency] that `placeCall` delegates to.
 */
class RemoteEmergencyGuardTest {

    private val emergencyNumbers = setOf("911", "112", "999")
    private val detector: (String) -> Boolean = { it in emergencyNumbers }

    @Test
    fun remoteEmergencyIsRefused() {
        assertTrue(shouldRefuseRemoteEmergency("911", remoteOriginated = true, isEmergency = detector))
        assertTrue(shouldRefuseRemoteEmergency("112", remoteOriginated = true, isEmergency = detector))
    }

    @Test
    fun remoteNonEmergencyIsAllowed() {
        assertFalse(
            shouldRefuseRemoteEmergency("5551234", remoteOriginated = true, isEmergency = detector)
        )
    }

    @Test
    fun remoteDetectionUsesRoutingNormalization() {
        val seen = mutableListOf<String>()
        val refused = shouldRefuseRemoteEmergency(
            number = " tel:\u200E٩١١;123 ",
            remoteOriginated = true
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
            shouldRefuseRemoteEmergency("sip:112@pbx.example", remoteOriginated = true, isEmergency = detector)
        )
    }

    @Test
    fun remoteBlankNumberIsNotEmergency() {
        var consulted = false
        val refused = shouldRefuseRemoteEmergency("   ", remoteOriginated = true) {
            consulted = true
            true
        }
        assertFalse(refused)
        assertFalse(consulted)
    }

    @Test
    fun remoteEmergencyLikeButDetectorSaysNoIsAllowed() {
        assertFalse(
            shouldRefuseRemoteEmergency("911", remoteOriginated = true) { false }
        )
    }

    @Test
    fun touchEmergencyIsNotRefusedAndSkipsDetector() {
        var consulted = false
        val refused = shouldRefuseRemoteEmergency("911", remoteOriginated = false) {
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
            shouldRefuseRemoteEmergency("911", remoteOriginated = false) {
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

    @Test
    fun remoteNumberIsRefusedWhereverTheDialStringReachesIt() {
        val reaching = listOf(
            "911,123", "911;123", "911p123", "911w123", ",911", ";911", "9,911", "5551234,,911",
            "tel:911,1", "Tel:911,1", "sip:911,123@pbx.example", "sip:%39%31%31@pbx.example",
            "\u0669\u0661\u0661,123", "*67911", "#31#911", "*31#112", "+911", "1911",
            "\"Desk 5\" <sip:911@pbx.example>"
        )
        for (number in reaching) {
            assertTrue(number, shouldRefuseRemoteEmergency(number, remoteOriginated = true, isEmergency = detector))
        }
        val ordinary = listOf(
            "5551234,123", "+1 (416) 911-5555", "9115550100", "4169115555;12", "*101#", "sip:alice@pbx.example",
            "sip:bob.w911x7@pbx.example", "sip:office911@pbx.example", "office911@pbx.example",
            "sip:office112@pbx.example"
        )
        for (number in ordinary) {
            assertFalse(number, shouldRefuseRemoteEmergency(number, remoteOriginated = true, isEmergency = detector))
        }
    }
}
