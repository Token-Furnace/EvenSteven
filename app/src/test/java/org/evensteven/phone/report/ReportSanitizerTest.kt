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
    fun stripsNumbersAsAsianAndRightToLeftKeyboardsTypeThem() {
        assertRemoved("call \uFF10\uFF19\uFF10\uFF0D\uFF11\uFF12\uFF13\uFF14\uFF0D\uFF15\uFF16\uFF17\uFF18 failed", "\uFF11\uFF12\uFF13\uFF14")
        assertRemoved("call 090\u22121234\u22125678 failed", "1234", "5678")
        assertRemoved("call 090\u30FC1234\u30FC5678 failed", "1234", "5678")
        assertRemoved("call \u200E090\u200E-\u200E1234\u200E-5678 failed", "1234", "5678")
    }

    @Test
    fun stripsIpv6NextToAColon() {
        assertRemoved("server:2001:db8::1 is down", "2001", "db8")
        assertRemoved("ip:2001:db8:0:1:2:3:4:5 is down", "2001", "db8")
        assertRemoved("2001:db8::1: timeout", "2001", "db8")
    }

    @Test
    fun stripsNamedAccountsAndPasswords() {
        assertRemoved("extension is 6109", "6109")
        assertRemoved("extension number 6109", "6109")
        assertRemoved("extensions 6109 and 6110", "6109", "6110")
        assertRemoved("ext6109", "6109")
        assertRemoved("username: alice", "alice")
        assertRemoved("password hunter2 fails", "hunter2")
        assertRemoved("Passwort: hunter2", "hunter2")
        assertRemoved("\u5BC6\u7801\uFF1Ahunter2", "hunter2")
        assertRemoved("server \u043F\u0440\u0438\u043C\u0435\u0440.\u0440\u0444 is down", "\u043F\u0440\u0438\u043C\u0435\u0440")
    }

    @Test
    fun stripsAddressesWrittenRightUpAgainstChineseText() {
        assertRemoved("\u670D\u52A1\u566810.0.0.5\u5931\u8D25", "10.0.0.5")
        assertRemoved("\u670D\u52A1\u56682001:db8::1\u5931\u8D25", "2001", "db8")
        assertRemoved("\u670D\u52A1\u5668pbx.example.com\u5931\u8D25", "pbx")
        assertRemoved("server m\u00FCller.de is down", "m\u00FCller", "ller")
        assertRemoved("server \u043F\u0440\u0438\u043C\u0435\u0440.com is down", "\u043F\u0440\u0438\u043C\u0435\u0440")
        assertRemoved("\u8BF7\u62E8ext 6109", "6109")
    }

    @Test
    fun ordinaryTechnicalTextStays() {
        listOf(
            "Call dropped at 12:34:56 after 30 seconds, error 404.",
            "Since version 1.1.9 the speaker button does nothing",
            "The password field is empty and the user list std::vector is short",
            "\u5931\u8D25.\u7136\u540E\u5D29\u6E83",
            "The extension list opens slowly",
            "Call to 911 screen: button too small",
        ).forEach { text ->
            val out = ReportSanitizer.sanitizeFreeText(text)
            assertEquals(text, out.text)
            assertFalse(out.warned)
        }
    }

    @Test
    fun ordinaryWordsAfterContactPrepositionsStay() {
        listOf(
            "No sound from the other side",
            "Test report from the lab phone",
            "Lost sound with Bluetooth audio",
            "I called the other side twice",
            "I reached voicemail after ten seconds",
            "The app froze when I switched from speaker to handset",
        ).forEach { text ->
            val out = ReportSanitizer.sanitizeFreeText(text)
            assertEquals(text, out.text)
            assertFalse(out.warned)
        }
    }

    @Test
    fun contactNamesAreRemoved() {
        listOf(
            "called Alice Smith",
            "from Alice Smith",
            "talked to the Bob Jones",
            "called alice smith",
            "from Élodie Martin",
        ).forEach { text ->
            val out = ReportSanitizer.sanitizeFreeText(text)
            assertTrue("'$text' survived in '${out.text}'", out.text != text)
            assertTrue(out.warned)
        }
        val lowercasePreposition = ReportSanitizer.sanitizeFreeText("from alice smith")
        assertEquals("from alice smith", lowercasePreposition.text)
        assertFalse(lowercasePreposition.warned)
    }
}
