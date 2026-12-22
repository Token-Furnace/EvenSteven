package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the issue #41 late-report wiring of the proof-flavor
 * [AndroidSmsSender] receiver (seat job D2): every carrier SENT/DELIVERED
 * broadcast must reach the carrier-SMS state machine even when its pending
 * entry is already gone, and a non-OK DELIVERED report must surface the
 * failure instead of vanishing. The receiver needs Android radio state, so
 * the wiring invariants are pinned on the source (repo precedent:
 * AndroidSmsSenderFailureLoggingTest); the pure mapping helpers stay pinned
 * in [AndroidSmsSenderTest].
 */
class AndroidSmsSenderLateReportWiringTest {

    private val source: String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("src/main/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
        File("app/src/main/java/org/evensteven/phone/sms/AndroidSmsSender.kt"),
    ).first { it.exists() }.readText()

    private fun receiverBranch(): String {
        val start = source.indexOf("private val receiver = object : BroadcastReceiver()")
        assertTrue("missing receiver", start >= 0)
        val end = source.indexOf("override fun send(", start)
        assertTrue("missing send() after the receiver", end > start)
        return source.substring(start, end)
    }

    @Test
    fun sentBroadcastRoutesToTheStateMachineEvenWhenPendingEntryIsGone() {
        val branch = receiverBranch()
        // The part id is parsed from the broadcast extra before any pending
        // lookup, so a report whose entry is gone (close() cleared the maps,
        // or an earlier DELIVERED removed it) still routes.
        assertTrue(
            "receiver must resolve the part id independently of the pending entry",
            branch.contains("val partId = parsePartKey(key) ?: return"),
        )
        assertTrue(
            "an OK SENT broadcast must forward to the onSentReport callback",
            branch.contains("onSentReport"),
        )
        assertTrue(
            "a non-OK SENT broadcast must forward to the onSentRefusedReport callback",
            branch.contains("onSentRefusedReport"),
        )
        assertTrue(
            "the SENT branch must submit the report off the broadcast thread",
            branch.contains("submitDeliveredCallback(deliveryExecutor, partId, callback)"),
        )
    }

    @Test
    fun deliveredBroadcastsRouteToTheStateMachineRegardlessOfPendingEntry() {
        val branch = receiverBranch()
        assertTrue(
            "an OK DELIVERED broadcast with the pending entry still present keeps onDelivered",
            branch.contains("pendingPart.partId") && branch.contains("onDelivered"),
        )
        assertTrue(
            "an OK DELIVERED broadcast with the pending entry gone must reconcile state without side effects",
            branch.contains("onLateDeliveredReport"),
        )
        assertTrue(
            "a non-OK DELIVERED broadcast must forward to the onDeliveryFailedReport callback",
            branch.contains("onDeliveryFailedReport"),
        )
        assertTrue(
            "the delivery_failed category log line must stay on the log channel",
            branch.contains("category=delivery_failed") && branch.contains("log("),
        )
    }

    @Test
    fun closeDrainsQueuedReportsBeforeClearingTheRegistries() {
        val start = source.indexOf("fun close()")
        assertTrue("missing close()", start >= 0)
        val end = source.indexOf("private fun ensureReceiverRegistered()", start)
        assertTrue("missing ensureReceiverRegistered() after close()", end > start)
        val window = source.substring(start, end)
        assertTrue(
            "close() must drain already-queued report callbacks before clearing",
            window.contains("awaitTermination"),
        )
        assertTrue(
            "close() must still clear the pending registries",
            window.contains("pending.clear()") && window.contains("multipartEntries.clear()"),
        )
    }
}
