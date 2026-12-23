package org.evensteven.phone.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSanitizerTest {

    @Test
    fun stripsEmailAndWarns() {
        val out = ReportSanitizer.sanitizeFreeText("reach me@example.com please")
        assertFalse(out.text.contains("me@example.com"))
        assertTrue(out.warned)
    }

    @Test
    fun stripsPhoneDigitRuns() {
        val out = ReportSanitizer.sanitizeFreeText("called 5551234567 twice")
        assertFalse(out.text.contains("5551234567"))
        assertTrue(out.warned)
    }

    @Test
    fun stripsPlusPhoneWithSeparators() {
        val out = ReportSanitizer.sanitizeFreeText("line +1 (555) 123-4567 x")
        assertFalse(out.text.contains("555"))
        assertTrue(out.warned)
    }

    @Test
    fun stripsSipUri() {
        val out = ReportSanitizer.sanitizeFreeText("register sip:alice@pbx.example")
        assertFalse(out.text.contains("sip:"))
        assertTrue(out.warned)
    }

    @Test
    fun stripsCredentialToken() {
        val out = ReportSanitizer.sanitizeFreeText("creds password=hunter2 sent")
        assertFalse(out.text.contains("hunter2"))
        assertTrue(out.warned)
    }

    @Test
    fun cleanTextDoesNotWarn() {
        val out = ReportSanitizer.sanitizeFreeText("dial tone cut after 3 rings")
        assertEquals("dial tone cut after 3 rings", out.text)
        assertFalse(out.warned)
    }

    private fun assertRemoved(input: String, vararg secrets: String) {
        val out = ReportSanitizer.sanitizeFreeText(input)
        secrets.forEach { assertFalse("'$it' survived in '${out.text}'", out.text.contains(it)) }
        assertTrue(out.warned)
    }

    @Test
    fun stripsPhoneNumbersInUsualForms() {
        assertRemoved("called 555-0100 today", "0100")
        assertRemoved("called 902-555-0100", "902", "0100")
        assertRemoved("called (902) 555 0100", "902", "0100")
        assertRemoved("called 1.902.555.0100", "902", "0100")
        assertRemoved("called 902 \u2013 555 \u2013 0100", "902", "0100")
        assertRemoved("call tel:911", "911")
        assertRemoved("رقمي ٩٠٢٥٥٥٠١٠٠", "٩٠٢", "٠١٠٠")
    }

    @Test
    fun stripsSipAccounts() {
        assertRemoved("SIPS:bob@pbx.example.com:5061;transport=tls fails", "bob", "pbx", "5061")
        assertRemoved("line 101@pbx does not register", "101", "pbx")
        assertRemoved("line alice@192.0.2.7:5060 fails", "alice", "192.0.2.7", "5060")
        assertRemoved("alice@[2001:db8::7] fails", "alice", "2001:db8")
        assertRemoved("ext. 6109 and account: 2207", "6109", "2207")
        assertRemoved("server pbx.example.com:5061 is down", "pbx", "example", "5061")
    }

    @Test
    fun stripsIpAddresses() {
        assertRemoved("from 192.0.2.7 port 5060", "192.0.2.7")
        assertRemoved("from 2001:db8:0:1:2:3:4:5 now", "2001", "db8")
        assertRemoved("from 2001:db8::1 now", "2001", "db8")
        assertRemoved("from [fe80::1%wlan0]:5060 now", "fe80", "wlan0")
        assertRemoved("loopback ::1 now", "::1")
    }

    @Test
    fun stripsEveryUrl() {
        assertRemoved("see https://x.example/secret/path now", "x.example", "secret")
    }

    @Test
    fun stripsSpokenPassword() {
        assertRemoved("my password is hunter2", "hunter2")
    }

    @Test
    fun ordinaryTechnicalTextStays() {
        listOf(
            "Call dropped at 12:34:56 after 30 seconds, error 404.",
            "Since version 1.1.9 the speaker button does nothing",
            "Call to 911 screen: button too small",
        ).forEach { text ->
            val out = ReportSanitizer.sanitizeFreeText(text)
            assertEquals(text, out.text)
            assertFalse(out.warned)
        }
    }
}
