package org.evensteven.flightrecorder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Credential-absence evidence (issue #744 slice 1, spec B.2): NO field type of
 * the event API takes a credential, and no credential-bearing object passes
 * through a recorder entry point into the output.
 */
class CredentialAbsenceTest {

    private data class SipAccount(val user: String, val password: String, val token: String)

    @Test
    fun event_api_has_no_credential_field_or_type() {
        val forbidden = listOf("password", "token", "secret", "pin", "credential", "auth", "key")
        for (field in FlightEvent::class.java.declaredFields) {
            val name = field.name.lowercase()
            for (bad in forbidden) {
                assertFalse("field ${field.name} looks like a credential holder", name.contains(bad))
            }
        }
        for (field in FlightCodec::class.java.declaredFields) {
            assertFalse(field.name.lowercase().contains("password"))
        }
    }

    @Test
    fun credential_bearing_object_never_reaches_output() {
        val d = File("/var/tmp/opencode/flightrecorder-test/cred")
        d.mkdirs()
        d.listFiles()?.forEach { it.delete() }
        val account = SipAccount("user@voip.ms", "hunter2-secret", "tok-abc123")
        val writer = FlightWriter(d, boot = 1L, pid = 2, sequenceStore = object : SequenceStore {
            override fun next(): Long = 1L
        }, fsync = FlightFsync.real, queueCapacity = 16, flushIntervalMs = 10, flushEventCount = 1)
        writer.start()
        // 1) an account object is not a JSON value: the entry point cannot record it
        val bad = FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("account" to account))
        assertTrue(writer.offer(bad))
        // 1b) the credential strings fed as plain strings through serializable f
        // fields under credential field names: refused by construction, never a record
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("password" to "hunter2-secret"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("auth" to "response=deadbeefcafe0123"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("token" to "tok-abc123", "authorization" to "Authorization: Digest"))))
        // 1c) the same strings under safe field names WOULD serialize: the canary proves it
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("probe_canary" to "canary-string-writes-ok"))))
        // 2) the SIP side records method/status/call-id/cseq only, never raw messages
        val parsed = FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT, id = "rx-1",
            f = mapOf("method" to "REGISTER", "status" to 401L, "callId" to "call-1", "cseq" to 1L))
        assertTrue(writer.offer(parsed))
        writer.stop()
        val out = (d.listFiles() ?: emptyArray()).filter { it.name.endsWith(".jsonl") }
            .flatMap { it.readLines() }.joinToString("\n")
        assertFalse(out.contains("hunter2-secret"))
        assertFalse(out.contains("tok-abc123"))
        assertFalse(out.contains("deadbeef"))
        assertFalse(out.contains("response="))
        assertFalse(out.contains("Authorization"))
        assertTrue(out.contains("REGISTER"))
        assertTrue(out.contains("call-1"))
        assertTrue(out.contains("canary-string-writes-ok"))
    }
}
