package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller ID name cap (issues #516/#557): hard cap 15 UTF-16 units counting
 * spaces, shared by sanitize (storage/import/engines) and truncate
 * (editor typing/paste). Already-saved longer values go out cut to 15
 * with no trailing space; a surrogate pair is never split.
 */
class SipAccountDataTest {

    @Test
    fun capIs15() {
        assertEquals(15, CALLER_ID_NAME_MAX_LENGTH)
    }

    @Test
    fun sanitize_keeps15AndCuts16() {
        assertEquals("123456789012345", sanitizeCallerIdName("123456789012345"))
        assertEquals("123456789012345", sanitizeCallerIdName("1234567890123456"))
        assertEquals("Cape Breton Com", sanitizeCallerIdName("Cape Breton Comforts"))
    }

    @Test
    fun sanitize_cutLandingOnSpace_hasNoTrailingSpace() {
        // 15th unit is a space: "12345678901234 " + more -> trimmed end.
        assertEquals("12345678901234", sanitizeCallerIdName("12345678901234 XYZ"))
    }

    @Test
    fun sanitize_dropsNonAsciiBeforeCap_neverSplitsEmoji() {
        // Non-ASCII is dropped (ASCII-only policy). Emoji (surrogate pair, both > 0x7E)
        // is removed, then remaining ASCII is capped at 15.
        val value = "12345678901234" + "🐰" + "tail" // 14 ASCII + emoji + 4 ASCII
        val out = sanitizeCallerIdName(value)
        assertEquals("12345678901234t", out) // "12345678901234" + "tail" capped to 15
        assertFalse(out.any { it.isHighSurrogate() || it.isLowSurrogate() })
        // 13 ASCII + emoji + "tail" -> "1234567890123tail" capped to 15.
        val kept = sanitizeCallerIdName("1234567890123" + "🐰" + "tail")
        assertEquals("1234567890123ta", kept)
        // Non-ASCII dropped, remaining ASCII kept (then capped/trimmed).
        assertEquals("Bgs", sanitizeCallerIdName("Bügs 🐰"))
        assertEquals("", sanitizeCallerIdName("🐰ü"))
    }

    @Test
    fun truncate_capsTypingAndPaste_surrogateSafe() {
        assertEquals("", truncateCallerIdName(""))
        assertEquals("Bugs Bunny", truncateCallerIdName("Bugs Bunny"))
        assertEquals(15, truncateCallerIdName("x".repeat(40)).length)
        val cut = truncateCallerIdName("12345678901234" + "🐰")
        assertEquals("12345678901234", cut)
        // Paste cut on a space: no trailing space remains in the field.
        assertEquals("12345678901234", truncateCallerIdName("12345678901234 XYZ"))
        // A space typed under the cap survives (ccpump #571 defect): the
        // editor applies truncate per keystroke, so trimming must only
        // happen when the input was actually cut.
        var typed = ""
        for (ch in "Bugs Bunny") typed = truncateCallerIdName(typed + ch)
        assertEquals("Bugs Bunny", typed)
        assertEquals("Bugs ", truncateCallerIdName("Bugs "))
    }

    // Issue #51 remainder 7: SipAccount.toString() must never render any
    // password (the generated data-class form would). Non-secret fields
    // stay visible for diagnosis.
    @Test
    fun toStringNeverRendersPasswords() {
        val account = SipAccount(
            displayName = "Alice",
            username = "alice",
            password = "sentinel-sip-password",
            domain = "example.com",
            signalingProxyPassword = "sentinel-socks-password",
            turnRelayPassword = "sentinel-turn-password",
        )
        val rendered = account.toString()
        assertFalse(rendered.contains("sentinel-sip-password"))
        assertFalse(rendered.contains("sentinel-socks-password"))
        assertFalse(rendered.contains("sentinel-turn-password"))
        assertTrue(rendered.contains("password=<redacted>"))
        assertTrue(rendered.contains("signalingProxyPassword=<redacted>"))
        assertTrue(rendered.contains("turnRelayPassword=<redacted>"))
        assertTrue(rendered.contains("alice"))
        assertTrue(rendered.contains("example.com"))
        assertTrue(rendered.contains("turnRelayTransport=TLS"))
    }

    // #750 Part B: SipAccount.videoEnabled defaults on (keep today's
    // behavior) and is a non-secret field rendered verbatim in toString().
    @Test
    fun videoEnabledDefaultsTrueAndIsRenderedInToString() {
        val account = SipAccount(
            displayName = "Alice",
            username = "alice",
            password = "sentinel-sip-password",
            domain = "example.com",
        )
        assertTrue(account.videoEnabled)
        val enabledRendered = account.toString()
        assertTrue(enabledRendered.contains("videoEnabled=true"))
        assertFalse(enabledRendered.contains("sentinel-sip-password"))
        val disabledRendered = account.copy(videoEnabled = false).toString()
        assertTrue(disabledRendered.contains("videoEnabled=false"))
    }

    @Test
    fun sanitize_stripsControlsQuotesAndTrims() {
        assertEquals("Bad Name", sanitizeCallerIdName("  Bad \"Name\"\u0007  "))
        assertEquals("", sanitizeCallerIdName("   "))
        assertEquals("", sanitizeCallerIdName(""))
    }
}
