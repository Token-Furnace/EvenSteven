package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.messaging.SipMessageOutcomePolicy
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NETLOSS-5 wiring pins. The pure outcome rules live in
 * `SipMessageOutcomePolicy` (core-messaging, behaviour-tested); this pins the
 * two Android-side wirings that cannot be host-executed:
 *
 * - `UnifiedCallCoordinator.settleSipMessage` (reached from
 *   `onSipMessageStateChanged`, after #747 pieces are taken out) must settle engine
 *   events through the policy instead of persisting the raw engine status,
 *   and a dispatched SIP MESSAGE must arm a no-verdict deadline that can only
 *   produce UNKNOWN.
 * - `VoipMessageRepository` must hold early callbacks for unknown ids, apply
 *   them on insert, and reconcile interrupted SIP sends at startup.
 *
 * Source-ordering pin (repo precedent: EngineSwitchSynchronizationTest,
 * SipMessageSendFailureSurfaceTest) because `UnifiedCallCoordinator` and
 * `VoipMessageRepository` need an Android runtime.
 */
class SipMessageStatusHonestyTest {

    private fun source(relative: String): String = listOf(
        File("src/main/java/$relative"),
        File("app/src/main/java/$relative"),
    ).first { it.exists() }.readText()

    private val coordinator by lazy {
        source("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    }
    private val repository by lazy {
        source("org/evensteven/phone/messaging/VoipMessageRepository.kt")
    }

    private fun coordinatorStateWindow(): String {
        val start = coordinator.indexOf("override fun onSipMessageStateChanged(")
        assertTrue("missing onSipMessageStateChanged", start >= 0)
        val next = coordinator.indexOf("\n    private fun ", start)
        return coordinator.substring(start, if (next > start) next else coordinator.length)
    }

    /** The one place both a plain SIP MESSAGE and an unclaimed #747 id are settled. */
    private fun coordinatorSettleWindow(): String {
        val start = coordinator.indexOf("private fun settleSipMessage(")
        assertTrue("missing settleSipMessage", start >= 0)
        val next = coordinator.indexOf("\n    private fun ", start + 10)
        return coordinator.substring(start, if (next > start) next else coordinator.length)
    }

    private fun coordinatorDeadlineWindow(): String {
        val start = coordinator.indexOf("private fun armSipMessageDeadline(")
        assertTrue("missing armSipMessageDeadline", start >= 0)
        val next = coordinator.indexOf("\n    private fun ", start + 10)
        return coordinator.substring(start, if (next > start) next else coordinator.length)
    }

    @Test
    fun coordinatorSettlesEngineEventsThroughThePolicy() {
        val callback = coordinatorStateWindow()
        assertTrue(
            "an event that is not a #747 piece must reach settleSipMessage",
            callback.contains("settleSipMessage(messageId, status, errorDetail)"),
        )
        assertFalse(
            "the engine callback must not write a status itself",
            callback.contains("updateStatus("),
        )
        val window = coordinatorSettleWindow()
        assertTrue(
            "engine events must be settled by SipMessageOutcomePolicy.decide",
            window.contains("SipMessageOutcomePolicy.decide("),
        )
        assertTrue(
            "a 2xx engine event is the only Accepted input",
            window.contains("SipMessageOutcomePolicy.Outcome.Accepted"),
        )
        assertTrue(
            "a final engine error carries its detail into Failed",
            window.contains("SipMessageOutcomePolicy.Outcome.Failed(errorDetail)"),
        )
        assertFalse(
            "the raw engine status must never be persisted without the policy",
            window.contains("updateStatus(messageId, status, errorDetail)"),
        )
    }

    @Test
    fun dispatchedSipMessageArmsANoVerdictDeadline() {
        assertTrue(
            "every stored SIP send must arm the deadline",
            coordinator.contains("row?.let { armSipMessageDeadline(it.id) }"),
        )
        val window = coordinatorDeadlineWindow()
        assertTrue(
            "the deadline must wait the named confirm window",
            window.contains("delay(SIP_MESSAGE_CONFIRM_TIMEOUT_MS)"),
        )
        assertTrue(
            "an expired deadline can only ask for NotConfirmed",
            window.contains("SipMessageOutcomePolicy.Outcome.NotConfirmed"),
        )
        assertFalse(
            "an expired deadline must never write SENT",
            window.contains("VoipMessageStatus.SENT"),
        )
    }

    @Test
    fun repositoryHoldsEarlyCallbacksAndReconcilesRestart() {
        assertTrue(
            "a status for a not-yet-inserted row must be held, not dropped",
            repository.contains("pendingStatusUpdates"),
        )
        val initBlock = repository.substringAfter("init {").substringBefore("\n    }")
        assertTrue("launch must go through start()", initBlock.contains("start("))
        val startBlock = repository.substringAfter("private fun start(").substringBefore("\n    }")
        assertTrue(
            "startup must reconcile interrupted SIP sends",
            startBlock.contains("reconcileInterruptedSipSends()"),
        )
        val retryBlock = repository.substringAfter("fun retry() {").substringBefore("\n    }")
        assertTrue(
            "texts copied after the start are reconciled too, but no send of this process",
            retryBlock.substringAfter("importLegacyStore()").contains("reconcileInterruptedSipSends(sentBeforeMs = startedAtMs)"),
        )
        val reconcile = repository.substringAfter("private fun reconcileInterruptedSipSends(")
            .substringBefore("\n    }")
        assertTrue(
            "interrupted sends are settled by the restart policy",
            reconcile.contains("SipMessageOutcomePolicy.afterRestart(id, status, detail)"),
        )
        assertTrue(
            "only SIP SIMPLE rows are reconciled here",
            reconcile.contains("VoipMessageTransport.SIP_SIMPLE.name"),
        )
    }

    /** #757: a refused SIP text must reach the row as Rejected, not be dropped and left "sending". */
    @Test
    fun aRefusedSipTextIsSettledAsRefusedOnBothPaths() {
        val mapping = Regex("VoipMessageStatus\\.REJECTED ->\\s+SipMessageOutcomePolicy\\.Outcome\\.Refused\\(errorDetail\\)")
        assertTrue("coordinator drops REJECTED", mapping.containsMatchIn(coordinatorSettleWindow()))
        assertTrue("repository drops REJECTED", mapping.containsMatchIn(repository))
    }

    /** Runs the rule the repository applies at startup, for every stored status. */
    @Test
    fun restartNeverTurnsAnInterruptedSendIntoSent() {
        for (status in VoipMessageStatus.entries) {
            assertEquals(
                "a plain message follows NotConfirmed exactly, from $status",
                SipMessageOutcomePolicy.decide(status, SipMessageOutcomePolicy.Outcome.NotConfirmed),
                SipMessageOutcomePolicy.afterRestart("plain", status, "detail"),
            )
        }
        val pieces = SipMessageOutcomePolicy.PIECES_ROW_PREFIX + "x"
        assertEquals(
            "last piece handed over, no answer seen: not confirmed",
            VoipMessageStatus.UNKNOWN,
            SipMessageOutcomePolicy.afterRestart(pieces, VoipMessageStatus.SENDING, "4 of 5 sent")?.status,
        )
        // CounterJoinSender reports SENDING before the last piece leaves, so
        // QUEUED proves that the text did not leave completely (#747).
        assertEquals(
            "pieces that never left: failed, with the count shown",
            SipMessageOutcomePolicy.Update(VoipMessageStatus.FAILED, "2 of 5 sent"),
            SipMessageOutcomePolicy.afterRestart(pieces, VoipMessageStatus.QUEUED, "2 of 5 sent"),
        )
    }
}
