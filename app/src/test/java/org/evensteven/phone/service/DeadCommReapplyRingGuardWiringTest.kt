package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 ring-time guard wiring pins for the dead-comm Bluetooth re-apply seam
 * (source-order style of BluetoothRouteCallStartWiringTest; the engine cannot
 * run in a unit test).
 *
 * While a SIM call merely rings beside the SIP leg, the communication device
 * belongs to the ringing SIM call. The callback-driven dead-comm re-apply must
 * not fight it: [scheduleBluetoothDeadCommReapply] gates on the app-wired
 * cellular-ringing provider at callback time (before any claim/post) and
 * re-checks it inside the posted block before the re-apply (the ring can start
 * or end between callback and execution). User taps keep their own re-assert
 * inside applyAudioRoute, which must stay free of the guard.
 */
class DeadCommReapplyRingGuardWiringTest {

    private val engine: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private val factory: String = listOf(
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneSipEngineFactoryProvider.kt")
    ).first { it.exists() }.readText()

    private val context: String = listOf(
        File("../sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngineFactoryContext.kt"),
        File("sip-api/src/main/kotlin/org/evensteven/phone/sip/SipEngineFactoryContext.kt")
    ).first { it.exists() }.readText()

    private val app: String = listOf(
        File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
        File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt")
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

    private val scheduleFn: String by lazy {
        body(
            engine,
            "private fun scheduleBluetoothDeadCommReapply(call: Call) {",
            "\n    /**\n     * #831 D1: re-establish"
        )
    }

    private val applyFn: String by lazy {
        body(
            engine,
            "private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {",
            "\n    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */"
        )
    }

    // -- callback-time gate: before any claim or post -------------------------

    @Test
    fun ringGatePrecedesClaimPostAndLogsTheSkip() {
        assertBefore(
            scheduleFn,
            "cellularCallRingingNow()",
            "bluetoothDeadCommReapplyBookkeeping.tryClaim(key)",
            "the ring gate must refuse before the attempt is claimed"
        )
        assertBefore(
            scheduleFn,
            "cellularCallRingingNow()",
            "mainHandler.post",
            "a refused-while-ringing callback must never post a re-apply"
        )
        assertTrue(
            "the skip must log category-only",
            scheduleFn.contains("bluetooth comm device auto-reapply skipped: SIM call ringing")
        )
    }

    // -- in-post re-check: the world can change between callback and post -----

    @Test
    fun ringRecheckInsidePostedBlockPrecedesTheReapply() {
        val posted = scheduleFn.substringAfter("mainHandler.post")
        assertBefore(
            posted,
            "cellularCallRingingNow()",
            "bluetoothDeadCommReapplyBookkeeping.recordAttempt(key)",
            "the in-post ring re-check must precede the counted attempt"
        )
        assertBefore(
            posted,
            "cellularCallRingingNow()",
            "applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)",
            "the in-post ring re-check must precede the re-apply"
        )
        assertTrue(
            "a guard skip inside the posted block still releases the claim in finally",
            posted.contains("finally")
        )
    }

    // -- the guard reads the app-wired provider, never a comm-device read ------

    @Test
    fun ringGateReadsTheInjectedProviderNotTheCommDeviceAtCallbackTime() {
        assertTrue(
            "the engine must consult the injected cellular-ringing provider",
            engine.contains("cellularCallRingingNow()")
        )
        val prePost = scheduleFn.substringBefore("mainHandler.post")
        assertFalse(
            "callback time must stay free of comm-device decisions (#831-followup P2)",
            prePost.contains("bluetoothCommDeviceActive()")
        )
    }

    // -- wiring: context field -> linphone factory pass-through -> app read ----

    @Test
    fun theProviderIsWiredFromTheFactoryContextThroughToTheEngine() {
        assertTrue(
            "sip-api context must declare the field",
            context.contains("val cellularCallRingingProvider: () -> Boolean")
        )
        assertTrue(
            "the linphone factory must pass the context field through",
            factory.contains("cellularCallRingingProvider = context.cellularCallRingingProvider")
        )
        assertTrue(
            "the engine constructor must take the provider",
            engine.contains("private val cellularCallRingingProvider: () -> Boolean")
        )
    }

    @Test
    fun theAppWiresTheLiveCellularRingingPhaseRead() {
        assertTrue(
            "the app must supply the provider in the engine context",
            app.contains("cellularCallRingingProvider = {")
        )
        assertTrue(
            "the read must come from the cellular primary phase",
            app.contains("snapshot.value.primary?.phase")
        )
        assertTrue(
            "the ring phases must be INCOMING/RINGING like isTelecomHoldWhileSimRinging",
            app.contains("CallPhase.INCOMING") && app.contains("CallPhase.RINGING")
        )
    }

    // -- user taps keep their own re-assert; the guard never touches them ------

    @Test
    fun theTapPathStaysFreeOfTheRingGuard() {
        assertFalse(
            "applyAudioRoute's own D1/D4 re-assert must not be ring-gated",
            applyFn.contains("cellularCallRingingNow")
        )
        assertTrue(
            "the tap re-assert call site must survive",
            applyFn.contains("reassertBluetoothCommunicationDevice()")
        )
    }
}
