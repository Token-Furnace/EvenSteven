package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #50 early media: the negotiated encryption is reported while the call
 * still rings and far-end media already flows, with the same derivation as the
 * Connected path. liblinphone's Core cannot be created in a host test, so these
 * pins keep the two early-media state transitions wired to the report.
 */
class LinphoneEarlyMediaEncryptionWiringTest {

    private val source: String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    private fun index(text: String, from: Int = 0): Int =
        source.indexOf(text, from).also { assertTrue("missing: $text", it >= 0) }

    @Test
    fun outgoingEarlyMediaReportsNegotiatedEncryptionBeforeConnected() {
        val branch = index("Call.State.OutgoingEarlyMedia -> {")
        val report = index("reportEarlyMediaEncryption(key, call)", branch)
        val connected = index("Call.State.Connected, Call.State.StreamsRunning -> {", report)
        assertTrue("the early-media report must sit in the OutgoingEarlyMedia branch", report < connected)
    }

    @Test
    fun incomingEarlyMediaReportsNegotiatedEncryptionForTheBoundCall() {
        val branch = index("Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {")
        val existing = index("val existing = storedKeyOf(call)", branch)
        val early = index("state == Call.State.IncomingEarlyMedia", existing)
        val report = index("reportEarlyMediaEncryption(existing, call)", early)
        val returned = index("return", report)
        assertTrue("report before the early return", report < returned)
    }

    @Test
    fun earlyDialogUpdateWhileUnansweredReportsNegotiatedEncryption() {
        val branch = index("Call.State.EarlyUpdatedByRemote -> {")
        val report = index("reportEarlyMediaEncryption(key, call)", branch)
        val updated = index("Call.State.UpdatedByRemote -> {", report)
        assertTrue("the early-dialog update must report before UpdatedByRemote", report < updated)
    }

    @Test
    fun reportDerivesEncryptionExactlyLikeTheConnectedPath() {
        val helper = index("private fun reportEarlyMediaEncryption(")
        index("fromLinphoneEncryption(call.currentParams?.mediaEncryption)", helper)
        val forward = index("listener.onCallEncryptionChanged(key, enc, verified, sas)", helper)
        assertTrue("the helper must forward enc/verified/sas", forward > helper)
    }

    /** #1566: one plain reading at the state change is not enough for the red banner. */
    @Test
    fun reportGoesThroughTheRepeatedReadAndStopsAtTheAnswer() {
        val helper = index("private fun reportEarlyMediaEncryption(")
        val answered = index("key in q850AnsweredKeys", helper)
        val check = index("earlyMediaEncryption.start(key, read)", answered)
        val forward = index("listener.onCallEncryptionChanged(key, enc, verified, sas)", helper)
        assertTrue("the report must come from the repeated read", check < forward)
        index("earlyMediaEncryption.forget(key)", index("private fun finishCall("))
    }

    @Test
    fun reportNeverRunsTheMandatoryEncryptionSettlePolicy() {
        val helper = index("private fun reportEarlyMediaEncryption(")
        // Report-only: no EncryptionConfirmationPolicy.decide / terminate inside.
        val end = source.indexOf("\n    }\n", helper)
        val body = source.substring(helper, if (end < 0) source.length else end)
        assertTrue("no settle policy inside the early-media report", !body.contains("EncryptionConfirmationPolicy.decide"))
        assertTrue("no termination inside the early-media report", !body.contains("Terminate"))
    }
}
