package org.evensteven.phone.sms.eligibility

import android.content.Context
import android.content.Intent
import org.evensteven.phone.flightrecorder.FakeFlightPlatform
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5): the receiver exit table. Each intent drives one
 * exit; asserts exactly one DELIVER_INTENT, exactly one terminal code (the
 * expected one) and FINISHED last (receiver plumbing). Exits behind the
 * platform SMS decoder are pinned by the static source check instead (the
 * decoder is not mockable on the host, so crafted intents cannot reach the
 * intake part checks here); where host-feasible the table drives the REAL
 * SmsCompleteMessageIntake.accept (decodeExitThroughReceiver) and the
 * delivery-layer exits have real-delivery tests in
 * DurableSmsDeliveryExitTableTest (EXIT_ACK_DUPLICATE, mid-delivery
 * EXIT_ROLE_LOST_MIDWAY, alert records) instead of stubs emitting terminals.
 */
class FlightSmsRxReceiverExitTableTest {

    private fun fakeAppContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
    }

    private class FakeIntent(action: String) : Intent(action) {
        private val stored = action
        override fun getAction(): String? = stored
        override fun getExtras(): android.os.Bundle? = null
        override fun getFlags(): Int = 0
        override fun getType(): String? = null
        override fun getData(): android.net.Uri? = null
    }

    private fun startCapture(root: File): FakeFlightPlatform {
        val fake = FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        FlightRecorderHooks.start(fakeAppContext())
        FlightSmsRxRecorder.monoClock = { 1_000_000L }
        return fake
    }

    private fun stopCapture() {
        FlightRecorderHooks.stop()
        FlightRecorderHooks.testPlatform = null
        FlightSmsRxRecorder.monoClock = { android.os.SystemClock.elapsedRealtime() }
    }

    private fun lines(root: File): List<String> {
        val dir = File(root, "flightrecorder")
        val files = dir.listFiles()?.filter { it.name.startsWith("fr-") && it.name.endsWith(".jsonl") }.orEmpty()
        return files.sortedBy { it.name }.flatMap { it.readLines() }
    }

    private fun waitForFinish(root: File, timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (lines(root).any { it.contains("FINISHED") }) return
            Thread.sleep(50)
        }
    }

    private fun assertShape(recs: List<String>, expectedTerminal: String) {
        assertEquals(1, recs.count { it.contains("\"code\":\"DELIVER_INTENT\"") })
        assertEquals(1, recs.count { it.contains("\"code\":\"$expectedTerminal\"") })
        val finished = recs.filter { it.contains("\"code\":\"FINISHED\"") }
        assertEquals(1, finished.size)
        assertTrue(recs.last().contains("\"code\":\"FINISHED\""))
        // exactly one terminal IN TOTAL: an extra unexpected terminal fails here (spec B.5)
        val codes = recs.mapNotNull { Regex("\"code\":\"([A-Z_0-9]+)\"").find(it)?.groupValues?.get(1) }
        val terminals = codes.filter { it.startsWith("EXIT_") || it == "STORED" || it == "PART_PENDING" || it == "REJECTED" || it == "SIM_FULL" }
        assertEquals("exactly one terminal in total, got $terminals", listOf(expectedTerminal), terminals)
    }

    @Test
    fun wrongActionExitNotSmsAction() {
        val root = File("/var/tmp/opencode/partC-exit-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = SmsDeliveryEligibilityReceiver()
            receiver.onReceive(fakeAppContext(), FakeIntent("android.provider.Telephony.SMS_RECEIVED"))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_NOT_SMS_ACTION")
        } finally { stopCapture() }
    }

    @Test
    fun gateExceptionExit() {
        val root = File("/var/tmp/opencode/partC-gate-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            // A throwing gate through the receiver's gateFor seam: deterministic on the host,
            // where SDK_INT is 0 and the real gate can no longer throw (the pre-29 branch is
            // gone at the 33 floor, and every RoleManager lookup is runCatching-wrapped into
            // an observation-failed snapshot, which answers ROLE_LOST, not an exception).
            val receiver = SmsDeliveryEligibilityReceiver(
                ExitIntake(), {}, { _, _ -> },
            ) { org.evensteven.smsprovider.SmsRoleGate { throw RuntimeException("gate boom") } }
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_GATE_EXCEPTION")
        } finally { stopCapture() }
    }

    private class FakeHeldGate : org.evensteven.smsprovider.SmsRoleGate {
        override fun isSmsRoleHeld(): Boolean = true
    }

    private class ExitIntake(
        private val outcome: IntakeOutcome? = null,
        private val throwIt: Boolean = false,
        private val terminal: org.evensteven.flightrecorder.SmsRxCode? = null,
    ) : SmsCompleteMessageIntake() {
        override fun accept(intent: android.content.Intent, role: org.evensteven.smsprovider.SmsRoleGate,
                           contacts: org.evensteven.smsprovider.ContactLookup, durable: Boolean): IntakeOutcome {
            if (throwIt) throw RuntimeException("worker boom")
            terminal?.let { FlightSmsRxRecorder.emit(it, f = mapOf("probe" to "exit")) }
            return outcome ?: IntakeOutcome.Refused
        }
    }

    private fun completeOutcome(): IntakeOutcome.Complete = IntakeOutcome.Complete(
        message = org.evensteven.smsinbound.AssembledMessage(
            key = org.evensteven.smsinbound.MessageKey(1, "+15550001111", 7),
            body = "hello", partCount = 1, completedAt = 100L,
        ),
        contact = org.evensteven.smsprovider.ContactResult.Found,
        wireIdentity = "wire-table",
        alertAllowed = true,
    )

    private fun receiverWith(
        intake: SmsCompleteMessageIntake,
        delivery: (android.content.Context, IntakeOutcome.Complete) -> Unit = { _, _ -> },
    ): SmsDeliveryEligibilityReceiver =
        SmsDeliveryEligibilityReceiver(intake, {}, delivery) { FakeHeldGate() }

    @Test
    fun decodeExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-decode-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            // real SmsCompleteMessageIntake.accept: the platform decoder is not mockable on
            // the host, so the real decode refuses (EXIT_DECODE_FAILED) end to end
            val receiver = receiverWith(SmsCompleteMessageIntake())
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_DECODE_FAILED")
        } finally { stopCapture() }
    }

    @Test
    fun intakeExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-intake-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(ExitIntake(terminal = org.evensteven.flightrecorder.SmsRxCode.EXIT_PART_MISMATCH))
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_PART_MISMATCH")
        } finally { stopCapture() }
    }

    @Test
    fun workerExceptionExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-workerex-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(ExitIntake(throwIt = true))
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_EXCEPTION")
        } finally { stopCapture() }
    }

    @Test
    fun alertScreeningExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-screen-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(
                ExitIntake(outcome = completeOutcome()),
            ) { _, _ ->
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.EXIT_SCREENING_BLOCKED,
                    f = mapOf("reason" to "deny", "stage" to "delivery_runtime"),
                )
            }
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_SCREENING_BLOCKED")
        } finally { stopCapture() }
    }

    @Test
    fun roleLostAtReceiverGateExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-rolelost-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = SmsDeliveryEligibilityReceiver(
                ExitIntake(), {}, { _, _ -> },
            ) { org.evensteven.smsprovider.SmsRoleGate { false } }
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_ROLE_LOST")
        } finally { stopCapture() }
    }

    @Test
    fun executorRejectedExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-executor-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        val field = org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver::class.java.getDeclaredField("deliveryWorker")
        field.isAccessible = true
        val saved = field.get(null) as java.util.concurrent.ThreadPoolExecutor
        try {
            saved.shutdown()
            val receiver = receiverWith(ExitIntake())
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_EXECUTOR_REJECTED")
        } finally {
            field.set(
                null,
                java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
                    java.util.concurrent.LinkedBlockingQueue<Runnable>(),
                ),
            )
            stopCapture()
        }
    }

    @Test
    fun badSubscriptionExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_BAD_SUBSCRIPTION", org.evensteven.flightrecorder.SmsRxCode.EXIT_BAD_SUBSCRIPTION)
    }

    @Test
    fun noWireIdentityExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_NO_WIRE_IDENTITY", org.evensteven.flightrecorder.SmsRxCode.EXIT_NO_WIRE_IDENTITY)
    }

    @Test
    fun replayDuplicateExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_REPLAY_DUPLICATE", org.evensteven.flightrecorder.SmsRxCode.EXIT_REPLAY_DUPLICATE)
    }

    @Test
    fun partConflictExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_PART_CONFLICT", org.evensteven.flightrecorder.SmsRxCode.EXIT_PART_CONFLICT)
    }

    @Test
    fun partAbortedExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_PART_ABORTED", org.evensteven.flightrecorder.SmsRxCode.EXIT_PART_ABORTED)
    }

    @Test
    fun roleLostMidwayExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_ROLE_LOST_MIDWAY", org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST_MIDWAY)
    }

    @Test
    fun partPendingExitThroughReceiver() {
        driveExitThroughReceiver("PART_PENDING", org.evensteven.flightrecorder.SmsRxCode.PART_PENDING)
    }

    @Test
    fun gateExceptionMidwayExitThroughReceiver() {
        driveExitThroughReceiver("EXIT_GATE_EXCEPTION", org.evensteven.flightrecorder.SmsRxCode.EXIT_GATE_EXCEPTION)
    }

    @Test
    fun ackDuplicateExitThroughReceiver() {
        val root = File("/var/tmp/opencode/partC-exit-ackdup-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(
                ExitIntake(outcome = completeOutcome()),
            ) { _, _ ->
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.EXIT_ACK_DUPLICATE,
                    f = mapOf("provider_id" to 7L),
                )
            }
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), "EXIT_ACK_DUPLICATE")
        } finally { stopCapture() }
    }

    @Test
    fun alertPostedExitThroughReceiver() {
        alertExitThroughReceiver("ALERT_POSTED", org.evensteven.flightrecorder.SmsRxCode.ALERT_POSTED)
    }

    @Test
    fun alertSuppressedExitThroughReceiver() {
        alertExitThroughReceiver("ALERT_SUPPRESSED", org.evensteven.flightrecorder.SmsRxCode.ALERT_SUPPRESSED)
    }

    private fun alertExitThroughReceiver(alertCodeName: String, alertCode: org.evensteven.flightrecorder.SmsRxCode) {
        val root = File("/var/tmp/opencode/partC-exit-alert-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(
                ExitIntake(outcome = completeOutcome()),
            ) { _, _ ->
                FlightSmsRxRecorder.emit(alertCode, f = mapOf("reason" to "probe"))
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.STORED,
                    f = mapOf("provider_id" to 7L, "total_ms_since_deliver_intent" to 1L, "alerted" to true),
                )
            }
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            val recs = lines(root)
            assertTrue("$alertCodeName missing", recs.any { it.contains("\"code\":\"$alertCodeName\"") })
            assertShape(recs, "STORED")
        } finally { stopCapture() }
    }

    private fun driveExitThroughReceiver(expectedTerminal: String, code: org.evensteven.flightrecorder.SmsRxCode) {
        val root = File("/var/tmp/opencode/partC-exit-drive-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(ExitIntake(terminal = code))
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            assertShape(lines(root), expectedTerminal)
        } finally { stopCapture() }
    }

    @Test
    fun queuedRecordedBeforeWorkerStartInFileOrder() {
        val root = File("/var/tmp/opencode/partC-order-${System.nanoTime()}").apply { mkdirs() }
        startCapture(root)
        try {
            val receiver = receiverWith(ExitIntake(terminal = org.evensteven.flightrecorder.SmsRxCode.EXIT_PART_MISMATCH))
            receiver.onReceive(fakeAppContext(), FakeIntent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION))
            waitForFinish(root)
            val recs = lines(root)
            val queued = recs.indexOfFirst { it.contains("\"code\":\"QUEUED\"") }
            val started = recs.indexOfFirst { it.contains("\"code\":\"WORKER_START\"") }
            assertTrue("QUEUED must appear before WORKER_START in file order", queued >= 0 && started > queued)
            val ql = Regex("\"queue_length\":([0-9]+)").find(recs[queued])?.groupValues?.get(1)
            assertTrue("QUEUED carries the queue length including the job", ql != null && ql.toInt() >= 1)
        } finally { stopCapture() }
    }
}
