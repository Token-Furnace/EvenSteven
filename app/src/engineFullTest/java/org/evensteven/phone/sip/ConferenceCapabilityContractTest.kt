package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.baresip.BaresipSipEngine
import org.evensteven.phone.sip.baresip.FakeBaresipPort
import org.evensteven.phone.sip.baresip.RecordingVoipListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #59 shared conference contract for both production engines.
 *
 * Every seat runs the same assertions:
 *  - the engine does not claim conference capability;
 *  - an unsupported merge request is refused (fail closed);
 *  - an unsupported participant removal is refused (fail closed);
 *  - a refused request does not touch the transport (no engine switch, no
 *    hangup/hold/DTMF side effect) and the live call survives.
 *
 * Seats and their host-testable surfaces:
 *  - Baresip: the real adapter over [FakeBaresipPort], run twice - with the
 *    native conference bit absent and present. The present branch had no test
 *    (audit #59: the JNI shim never sets CAP_CONF, so it used to be dead).
 *  - Linphone: [LinphoneEngine] builds the native Linphone core in its
 *    constructor, so it cannot be instantiated on the host JVM. Its seat pins
 *    the same answers from the production source (precedent:
 *    EngineSwitchSynchronizationTest source regressions and the pure
 *    linphoneRegistrationFields helper tested by LinphoneRegistrationFieldsTest).
 *    No native Linphone run is simulated.
 */
class ConferenceCapabilityContractTest {

    /**
     * One engine's answer to the shared contract. Linphone's lambdas read the
     * source-level answer; Baresip's execute the real adapter.
     */
    private class ConferenceSeat(
        val name: String,
        val canConference: () -> Boolean,
        val mergeRefused: () -> Boolean,
        val removeRefused: () -> Boolean,
        /** Transport side effects (or "call-lost") observed for the refusals. */
        val transportTouched: () -> List<String>,
    )

    private fun assertSharedConferenceContract(seat: ConferenceSeat) {
        assertFalse(
            "${seat.name}: must not claim conference capability",
            seat.canConference(),
        )
        assertTrue("${seat.name}: merge must be refused", seat.mergeRefused())
        assertTrue("${seat.name}: participant removal must be refused", seat.removeRefused())
        assertEquals(
            "${seat.name}: a refused conference must leave the transport and call untouched",
            emptyList<String>(),
            seat.transportTouched(),
        )
    }

    // ---------------------------------------------------------- Baresip seat

    private fun account() = SipAccount(
        id = "acc-1",
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        enabled = true,
    )

    private fun baresipSeat(nativeConf: Boolean): ConferenceSeat {
        val port = FakeBaresipPort().apply { caps = caps.copy(conf = nativeConf) }
        val engine = BaresipSipEngine(port, RecordingVoipListener())
        engine.syncAccounts(listOf(account()))
        val key = requireNotNull(engine.makeCall("acc-1", "sip:bob@example.com")) {
            "Baresip call was not started"
        }
        return ConferenceSeat(
            name = "Baresip(nativeConf=$nativeConf)",
            canConference = engine::canConference,
            mergeRefused = { !engine.mergeIntoConference(listOf(key)) },
            removeRefused = { !engine.removeParticipant(key) },
            transportTouched = {
                buildList {
                    addAll(port.answered.map { "answered:$it" })
                    addAll(port.declined.map { "declined:$it" })
                    addAll(port.hungUp.map { "hungUp:$it" })
                    addAll(port.held.map { "held:$it" })
                    addAll(port.dtmf.map { "dtmf:$it" })
                    if (!engine.hasCall(key)) add("call-lost:$key")
                }
            },
        )
    }

    @Test
    fun baresipSatisfiesSharedContractWithoutNativeConference() {
        assertSharedConferenceContract(baresipSeat(nativeConf = false))
    }

    @Test
    fun baresipSatisfiesSharedContractEvenWhenNativeConferenceIsAdvertised() {
        // #59 audit: Capabilities.conf = true is still not a capability while
        // the port exposes no conference operation. The answer must not change.
        assertSharedConferenceContract(baresipSeat(nativeConf = true))
    }

    // --------------------------------------------------------- Linphone seat

    private fun source(relative: String): String =
        listOf(File(relative), File("app/$relative"))
            .first { it.exists() }
            .readText()

    private fun functionBody(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end after $start", to > from)
        return source.substring(from, to)
    }

    /** The literal the Linphone override returns; exactly one override may exist. */
    private fun declaredConferenceCapability(source: String): Boolean {
        val matches = Regex("""override fun canConference\(\): Boolean = (true|false)""")
            .findAll(source)
            .toList()
        assertEquals("LinphoneEngine must declare exactly one literal canConference override", 1, matches.size)
        return matches.single().groupValues[1].toBoolean()
    }

    /**
     * True when every guard returns false before the SDK call is reached, so
     * an unsupported request can never touch the native conference.
     */
    private fun refusesBeforeSdk(body: String, sdkCall: String, vararg guards: String): Boolean {
        val call = body.indexOf(sdkCall)
        if (call < 0) return false
        return guards.all { guard ->
            val at = body.indexOf(guard)
            at in 0 until call && body.substring(at, call).contains("return false")
        }
    }

    private fun linphoneSeat(): ConferenceSeat {
        val source = source("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        val merge = functionBody(
            source,
            "override fun mergeIntoConference(keys: List<String>): Boolean {",
            "override fun canConference(): Boolean",
        )
        val remove = functionBody(
            source,
            "override fun removeParticipant(key: String): Boolean {",
            "override fun sendDtmf(",
        )
        return ConferenceSeat(
            name = "LinphoneEngine",
            canConference = { declaredConferenceCapability(source) },
            mergeRefused = {
                refusesBeforeSdk(merge, "core.addToConference(", "if (keys.isEmpty())", "if (call == null)")
            },
            removeRefused = {
                refusesBeforeSdk(remove, "core.removeFromConference(", "if (call == null)")
            },
            transportTouched = { emptyList() },
        )
    }

    @Test
    fun linphoneSatisfiesSharedContractAtItsHostTestableSurface() {
        assertSharedConferenceContract(linphoneSeat())
    }

    // ------------------------------------------------- coordinator parity

    private fun coordinatorSource(): String =
        source("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")

    @Test
    fun coordinatorGatesMergeOnThePortCapabilityBeforeAnyEngineCall() {
        val merge = functionBody(
            coordinatorSource(),
            "fun mergeConference() {",
            "fun selectAudioRoute(",
        )
        val gate = merge.indexOf("if (!eng.canConference())")
        val attempt = merge.indexOf("eng.mergeIntoConference(")
        assertTrue("capability gate must exist", gate >= 0)
        assertTrue("capability gate must precede the merge attempt", attempt > gate)
        assertTrue(
            "an unsupported engine must return before the merge attempt",
            merge.substring(gate, attempt).contains("return"),
        )
    }

    @Test
    fun coordinatorDoesNotSwitchEnginesOnUnsupportedConference() {
        val merge = functionBody(
            coordinatorSource(),
            "fun mergeConference() {",
            "fun selectAudioRoute(",
        )
        // No engine swap, factory lookup or concrete engine type may appear
        // in the conference path; unsupported stays a refusal, never a switch.
        for (forbidden in listOf(
            "ensureEngine(",
            "disposeEngine(",
            "SipEngineFactoryRegistry",
            "engineKind =",
            "LinphoneEngine",
            "BaresipSipEngine",
        )) {
            assertFalse(
                "mergeConference must not switch engines on unsupported ($forbidden)",
                merge.contains(forbidden),
            )
        }
    }

    @Test
    fun mergeTileIsDerivedFromTheSamePortCapability() {
        val source = coordinatorSource()
        val gate = source.indexOf("engine?.canConference() == true")
        val publish = source.indexOf("copy(canMerge = true)")
        assertTrue("canConference gate must exist", gate >= 0)
        assertTrue("canMerge=true must be published after the gate", publish > gate)
    }
}
