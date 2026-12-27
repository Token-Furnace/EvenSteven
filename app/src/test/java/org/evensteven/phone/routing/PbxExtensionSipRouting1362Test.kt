package org.evensteven.phone.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor

/**
 * Routing-level Done-when cases for #1362: dialling PBX extensions 101-104 on a SIP line.
 *
 * Pinned end-to-end through [CallRouter.route] driven by the real [AndroidEmergencyDetector]
 * behind its internal [AndroidEmergencyDetector.PlatformEmergencyLookup] seam, so the detector's
 * country/carrier answer reaches the placement decision:
 *  - on a phone whose SIM/network country does not use 101-104 for emergencies, those extensions
 *    dial on the chosen SIP line (even with forceEmergencyViaSim=true);
 *  - where 101-104 are emergency numbers (Android says so via platform true, or the platform
 *    country/carrier emergency-number list contains them) they still go to the SIM, never SIP.
 * Plain JUnit, nothing is dialed and no emergency number is ever placed.
 */
class PbxExtensionSipRouting1362Test {

    private val sim1Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_1", 0)
    private val sim2Id = CallLineId.Sim("com.android.phone", "com.android.phone.TelephonyConnectionService", "sim_sub_2", 0)
    private val sip1Id = CallLineId.Sip("sip_pbx_1")

    private val sim1 = SimLineDescriptor(sim1Id, 0, "Carrier A", customName = "Personal", phoneNumber = "+12025550101")
    private val sim2 = SimLineDescriptor(sim2Id, 1, "Carrier B", customName = "Work", phoneNumber = "+12025550102")

    private val sip1Online = SipLineDescriptor(
        accountId = sip1Id.accountId,
        displayName = "Local PBX",
        username = "101",
        domain = "192.168.1.10",
        enabled = true,
        registrationState = RegistrationState.REGISTERED,
        registrationDetail = "OK"
    )

    private val fullLines = AvailableLinesSnapshot(sims = listOf(sim1, sim2), sips = listOf(sip1Online))

    /** The fixed detector, driven only through its seam: definitive platform answer + country list. */
    private fun detector(platformAnswer: (String) -> Boolean?, countryList: Set<String>?): AndroidEmergencyDetector =
        AndroidEmergencyDetector(
            object : AndroidEmergencyDetector.PlatformEmergencyLookup {
                override fun isEmergencyNumber(number: String): Boolean? = platformAnswer(number)
                override fun emergencyNumbersOrNull(): Set<String>? = countryList
            }
        )

    // =====================================================================
    // Done-when case 1: SIM/network country does NOT use 101-104 for emergencies.
    // Platform answered definitively false and the authoritative country/carrier list
    // is present without 101-104 => the extensions dial on the chosen SIP line.
    // =====================================================================

    @Test
    fun `non-emergency country SIP-selected 101 with forceEmergencyViaSim=true dials the chosen SIP line`() {
        val d = detector(
            platformAnswer = { false }, // definitive platform "not emergency"
            countryList = setOf("112", "911", "999") // country list omits 101-104
        )
        val result = CallRouter.route(
            rawNumber = "101",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = d
        )
        assertTrue("101 must not be forced to cellular in a non-emergency country", result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision
        assertTrue("101 must dial on the chosen SIP line, not EmergencyCellular", decision is RouteDecision.PlaceSipCall)
        val sip = decision as RouteDecision.PlaceSipCall
        assertEquals("sip_pbx_1", sip.accountId)
        assertEquals("Local PBX", sip.accountLabel)
        assertEquals("sip:101@192.168.1.10", sip.target)
        assertFalse("101 is not an emergency here, so no Telecom bypass is required", sip.bypassTelecomForEmergency)
    }

    @Test
    fun `non-emergency country extensions 102 103 104 dial on the chosen SIP line under forceEmergencyViaSim`() {
        val d = detector(
            platformAnswer = { false },
            countryList = setOf("112", "999", "000", "110")
        )
        for (extension in listOf("102", "103", "104")) {
            val result = CallRouter.route(
                rawNumber = extension,
                requestedLine = sip1Id,
                lines = fullLines,
                policy = RoutingPolicy(forceEmergencyViaSim = true),
                emergencyDetector = d
            )
            assertTrue("$extension must proceed on SIP in a non-emergency country", result is RouteResult.Proceed)
            val decision = (result as RouteResult.Proceed).decision
            assertTrue("$extension must dial on the chosen SIP line", decision is RouteDecision.PlaceSipCall)
            val sip = decision as RouteDecision.PlaceSipCall
            assertEquals("sip_pbx_1", sip.accountId)
            assertEquals("sip:$extension@192.168.1.10", sip.target)
        }
    }

    @Test
    fun `non-emergency country genuine 112 emergency still goes to emergency cellular`() {
        val d = detector(
            platformAnswer = { num -> num == "112" }, // platform says 112 emergency
            countryList = setOf("112", "911")
        )
        val emergency = CallRouter.route(
            rawNumber = "112",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = d
        )
        val emergencyDecision = (emergency as RouteResult.Proceed).decision
        assertTrue("112 stays emergency-cellular in the same non-emergency country", emergencyDecision is RouteDecision.PlaceEmergencyCellular)
    }

    // =====================================================================
    // Done-when case 2: 101-104 ARE emergencies where the country/platform says so
    // => they still go to the SIM, never to the chosen SIP line.
    // =====================================================================

    @Test
    fun `platform true keeps SIP-selected 101-104 on emergency cellular not SIP`() {
        val d = detector(
            platformAnswer = { num -> num in setOf("101", "102", "103", "104") }, // Android says so
            countryList = null
        )
        for (extension in listOf("101", "102", "103", "104")) {
            val result = CallRouter.route(
                rawNumber = extension,
                requestedLine = sip1Id,
                lines = fullLines,
                policy = RoutingPolicy(forceEmergencyViaSim = true),
                emergencyDetector = d
            )
            assertTrue("$extension must proceed when Android says emergency", result is RouteResult.Proceed)
            val decision = (result as RouteResult.Proceed).decision
            assertTrue("$extension must never dial on SIP when Android says emergency", decision !is RouteDecision.PlaceSipCall)
            assertTrue("$extension must go to emergency cellular", decision is RouteDecision.PlaceEmergencyCellular)
            val emergency = decision as RouteDecision.PlaceEmergencyCellular
            assertEquals(extension, emergency.number)
            assertEquals(sim1, emergency.preferredSim)
        }
    }

    @Test
    fun `platform country list containing 101 routes SIP-selected 101 to EmergencyCellular not SIP`() {
        val d = detector(
            platformAnswer = { false }, // platform isEmergencyNumber false, but the list is authoritative
            countryList = setOf("112", "911", "101", "102", "103", "104")
        )
        val result = CallRouter.route(
            rawNumber = "101",
            requestedLine = sip1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = d
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision
        assertTrue("101 in the country emergency list must not dial on SIP", decision !is RouteDecision.PlaceSipCall)
        assertTrue("101 in the country emergency list must go to EmergencyCellular", decision is RouteDecision.PlaceEmergencyCellular)
        val emergency = decision as RouteDecision.PlaceEmergencyCellular
        assertEquals("101", emergency.number)
        assertEquals(sim1, emergency.preferredSim)
    }

    @Test
    fun `emergency 101 SIM-selected still dials via the chosen SIM as emergency not SIP fallback`() {
        val d = detector(
            platformAnswer = { num -> num == "101" }, // Android says so
            countryList = null
        )
        val result = CallRouter.route(
            rawNumber = "101",
            requestedLine = sim1Id,
            lines = fullLines,
            policy = RoutingPolicy(forceEmergencyViaSim = true),
            emergencyDetector = d
        )
        assertTrue(result is RouteResult.Proceed)
        val decision = (result as RouteResult.Proceed).decision
        assertTrue("emergency 101 must stay cellular", decision is RouteDecision.PlaceCellularCall)
        val cellular = decision as RouteDecision.PlaceCellularCall
        assertEquals(sim1, cellular.sim)
        assertEquals("101", cellular.number)
        assertTrue("101 must be placed as an emergency call on the SIM", cellular.isEmergency)
    }

    @Test
    fun `platform country list containing 102 103 104 keeps them on emergency cellular not SIP`() {
        val d = detector(
            platformAnswer = { false },
            countryList = setOf("112", "911", "102", "103", "104")
        )
        for (extension in listOf("102", "103", "104")) {
            val result = CallRouter.route(
                rawNumber = extension,
                requestedLine = sip1Id,
                lines = fullLines,
                policy = RoutingPolicy(forceEmergencyViaSim = true),
                emergencyDetector = d
            )
            assertTrue(result is RouteResult.Proceed)
            val decision = (result as RouteResult.Proceed).decision
            assertTrue("$extension in the country list must not dial on SIP", decision !is RouteDecision.PlaceSipCall)
            assertTrue("$extension in the country list must go to EmergencyCellular", decision is RouteDecision.PlaceEmergencyCellular)
        }
    }
}
