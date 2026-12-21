package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pin (proposed test 1 in the lead hunt): a SIP
 * engine whose `sendSipMessage` returns null must surface as a recorded
 * FAILED outgoing row plus a `VoipMessageSendResult.Failed` return — never
 * a silent success or a vanished send.
 *
 * Source-ordering pin (repo precedent: EngineSwitchSynchronizationTest)
 * because `UnifiedCallCoordinator` needs an Android runtime and this
 * module ships host JUnit only. The behaviour asserted here already
 * exists in `sendSipMessage`; this test guards it against regression.
 */
class SipMessageSendFailureSurfaceTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun sendSipMessageWindow(): String {
        val start = source.indexOf("fun sendSipMessage(")
        assertTrue("missing sendSipMessage declaration", start >= 0)
        return source.substring(start, minOf(source.length, start + 9000))
    }

    @Test
    fun coordinatorEngineNullMessageResultRecordsFailedAndSurfacesError() {
        val window = sendSipMessageWindow()
        // counter-join #747: the legacy send passes effectiveBody via legacyBody
        // (chosen replacement or cleanBody); pin stays variable-agnostic here.
        val engineCall = window.indexOf("val msgId = eng.sendSipMessage(accountId, cleanTarget, legacyBody)")
        assertTrue("engine sendSipMessage call missing", engineCall >= 0)
        val refusal = window.substring(engineCall)
        val failedRecord = refusal.indexOf("status = VoipMessageStatus.FAILED")
        val failedReturn = refusal.indexOf("VoipMessageSendResult.Failed(err)")
        assertTrue(
            "null engine result must record the outgoing row FAILED",
            failedRecord >= 0
        )
        assertTrue(
            "null engine result must record a non-blank errorDetail on the FAILED row",
            refusal.contains("errorDetail = err")
        )
        assertTrue(
            "null engine result must return VoipMessageSendResult.Failed(err) to the caller",
            failedReturn >= 0
        )
        assertTrue(
            "the FAILED row must be recorded before the Failed result is returned",
            failedRecord < failedReturn
        )
    }

    @Test
    fun coordinatorEngineMessageIdRecordsSendingRowAndDispatches() {
        val window = sendSipMessageWindow()
        // counter-join #747: the legacy send passes effectiveBody via legacyBody
        // (chosen replacement or cleanBody); pin stays variable-agnostic here.
        val engineCall = window.indexOf("val msgId = eng.sendSipMessage(accountId, cleanTarget, legacyBody)")
        assertTrue("engine sendSipMessage call missing", engineCall >= 0)
        val accepted = window.substring(engineCall)
        assertTrue(
            "a dispatched engine message id must record the row SENDING",
            accepted.contains("status = VoipMessageStatus.SENDING")
        )
        assertTrue(
            "a dispatched engine message id must return Dispatched",
            accepted.contains("VoipMessageSendResult.Dispatched(msgId, canonicalThreadKey)")
        )
    }
}
