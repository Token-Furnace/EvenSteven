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
        // credential-ish keys in ANY casing and free-form spellings are refused by the
        // case-insensitive structural pattern, not by an exact lowercase deny-list
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("Authorization" to "Bearer lab-canary-401"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("auth_token" to "tok-canary-402"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("response" to "response=deadbeefcafe0456"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("note-to-password" to "pw-canary-403"))))
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("API_KEY" to "key-canary-404", "Webpush_Key" to "push-canary-405"))))
        // 1c) the same strings under safe field names WOULD serialize: the canary proves it
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("probe_canary" to "canary-string-writes-ok"))))
        // a SAFE name carrying a credential VALUE is not refused either: the refusal is
        // structural on names, the codec cannot know values (spec B.2 by construction)
        assertTrue(writer.offer(FlightEvent(seq = 0L, wall = "w", mono = 1L, boot = 1L, pid = 2,
            src = FlightSource.SMS_RX, code = SmsRxCode.DELIVER_INTENT,
            f = mapOf("note" to "safe-note-canary-406"))))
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
        assertFalse(out.contains("Bearer lab-canary-401"))
        assertFalse(out.contains("tok-canary-402"))
        assertFalse(out.contains("deadbeefcafe0456"))
        assertFalse(out.contains("pw-canary-403"))
        assertFalse(out.contains("key-canary-404"))
        assertFalse(out.contains("push-canary-405"))
        assertTrue(out.contains("REGISTER"))
        assertTrue(out.contains("call-1"))
        assertTrue(out.contains("canary-string-writes-ok"))
        assertTrue(out.contains("safe-note-canary-406"))
    }
}
