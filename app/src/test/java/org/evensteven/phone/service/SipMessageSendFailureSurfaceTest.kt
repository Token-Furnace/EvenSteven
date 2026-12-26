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
        val engineCall = window.indexOf("val msgId = eng.sendSipMessage(accountId, cleanTarget, cleanBody)")
        assertTrue("engine sendSipMessage call missing", engineCall >= 0)
        val refusal = window.substring(engineCall)
        val failedRecord = refusal.indexOf("settleSipSend(it.id, VoipMessageStatus.FAILED, err)")
        val failedReturn = refusal.indexOf("VoipMessageSendResult.Failed(err, storedInThread = voipMessageRepository != null)")
        assertTrue(
            "null engine result must record the outgoing row FAILED",
            failedRecord >= 0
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

    /** With a full disk a text sent first would leave without a row and without an outcome. */
    @Test
    fun theRowIsStoredBeforeTheEngineIsAskedAndTheEngineIdIsLinkedToIt() {
        val window = sendSipMessageWindow()
        val engineCall = window.indexOf("val msgId = eng.sendSipMessage(accountId, cleanTarget, cleanBody)")
        val stored = window.indexOf("repo.recordBeforeSending(")
        val refused = window.indexOf(") ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_store_unavailable))")
        assertTrue("store, refuse when that failed, then send", stored in 0 until refused && refused < engineCall)
        val accepted = window.substring(engineCall)
        assertTrue(accepted.contains("linkEngineId(msgId, it.id)"))
        assertTrue(accepted.contains("VoipMessageSendResult.Dispatched(row?.id ?: msgId, canonicalThreadKey)"))
    }

    /** An unsaved text is not in its thread: also with the thread open it needs a notification of its own. */
    @Test
    fun anUnsavedTextAlwaysGetsItsOwnNotification() {
        val intake = source.substringAfter("override fun onSipMessageReceived(").substringBefore("override fun onSipMessageStateChanged(")
        assertTrue(intake.contains("repository.receiveSipText("))
        assertTrue(intake.contains("unsaved = true"))
        assertTrue(intake.contains("if (!unsaved && activeMessageThreadKey == saved.threadKey)"))
        assertTrue(intake.contains("tag = if (unsaved) saved.id else null"))
    }
}
