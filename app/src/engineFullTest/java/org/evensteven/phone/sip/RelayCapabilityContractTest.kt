package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.sip.baresip.BaresipSipEngine
import org.evensteven.phone.sip.baresip.FakeBaresipPort
import org.evensteven.phone.sip.baresip.RecordingVoipListener
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #53 relay-capability contract for both production engines.
 *
 * Every seat runs the same assertion: the engine does not claim native
 * (standalone `RELAY_ONLY`) relay capability.
 *
 * Seats and their host-testable surfaces (pattern:
 * ConferenceCapabilityContractTest):
 *  - Baresip: the real adapter over [FakeBaresipPort], run twice - with the
 *    native TURN bit absent and present. The bit must not change the answer:
 *    BaresipSipEngine admission deliberately ignores it until a
 *    RelayTerminationPolicy-equivalent guard exists, and the pinned shim
 *    never sets it.
 *  - Linphone: [LinphoneEngine] builds the native core in its constructor and
 *    cannot run on the host JVM, so its seat pins that the production source
 *    declares no override (it inherits the SipEngine default). The existing
 *    LinphoneSocksTurnContractTest already pins its admission flag.
 *
 * The sip-api seat (SipEngineRelayCapabilityContractTest) pins the default
 * and that the SOCKS5+TURN plugin relay path below the engines is unchanged.
 */
class RelayCapabilityContractTest {

    // ---------------------------------------------------------- Baresip seat

    private fun baresipEngine(nativeTurnRelay: Boolean): Pair<BaresipSipEngine, FakeBaresipPort> {
        val port = FakeBaresipPort().apply {
            caps = caps.copy(turnRelay = nativeTurnRelay)
        }
        return BaresipSipEngine(port, RecordingVoipListener()) to port
    }

    @Test
    fun baresipDoesNotClaimNativeRelay() {
        val (engine, port) = baresipEngine(nativeTurnRelay = false)
        assertFalse("pinned shim must not advertise TURN relay", port.capabilities().turnRelay)
        assertFalse("BaresipSipEngine must inherit the fail-closed default", engine.canNativeRelay())
    }

    @Test
    fun baresipStaysFailClosedEvenWhenThePortAdvertisesTurnRelay() {
        // #53 audit remainder 4: the port bit alone is not a capability while
        // Baresip has no RelayTerminationPolicy-equivalent call-time guard.
        val (engine, port) = baresipEngine(nativeTurnRelay = true)
        assertTrue("seat setup: the port advertises the bit", port.capabilities().turnRelay)
        assertFalse("a port bit must not silently grant the engine capability", engine.canNativeRelay())
    }

    // --------------------------------------------------------- Linphone seat

    private fun source(relative: String): String =
        listOf(File(relative), File("app/$relative"))
            .first { it.exists() }
            .readText()

    @Test
    fun linphoneDeclaresNoOverrideAndInheritsTheFailClosedDefault() {
        val source = source("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        assertFalse(
            "LinphoneEngine must not override canNativeRelay without a RelayTerminationPolicy-equivalent guard",
            Regex("""override fun canNativeRelay\s*\(""").containsMatchIn(source),
        )
    }
}
