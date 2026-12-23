package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 privacy boundary: caption text lives in the in-memory ring for the
 * authenticated transport, but the logcat form of the same event is redacted
 * with the existing sanitizer and the call key is bounded to a token.
 */
class EvenStevenCaptionLogRedactionTest {

    private fun caption(text: String?, call: String = "call-1", reason: String? = null) =
        EvenStevenEvent.Caption(
            tMono = 1, tWall = 2, screen = "incall", call = call, kind = "partial",
            side = "near", text = text, reason = reason,
        )

    @Test
    fun logForm_dropsCaptionTextEntirely() {
        // Independent audit (2026-12-22): the sanitizer masks PII patterns but
        // keeps ordinary prose, so logcat must carry no caption text at all.
        val event = caption("call me at 5551234567")
        val logged = EvenStevenEventJson.toJson(EvenStevenEventSanitizer.redactForLog(event))
        assertFalse(logged.contains("5551234567"))
        assertFalse(logged.contains("call me at"))
        assertTrue(org.json.JSONObject(logged).isNull("text"))
        // Metadata survives for debugging.
        assertTrue(logged.contains("\"kind\":\"partial\""))
    }

    @Test
    fun toString_neverPrintsCaptionText() {
        val event = caption("secret sentence 5551234567")
        val printed = event.toString()
        assertFalse(printed.contains("secret sentence"))
        assertFalse(printed.contains("5551234567"))
        assertTrue(printed.contains("[redacted]"))
    }

    @Test
    fun logForm_neverCarriesCredentialShapedText() {
        val event = caption("password=hunter2")
        val logged = EvenStevenEventJson.toJson(EvenStevenEventSanitizer.redactForLog(event))
        assertFalse(logged.contains("hunter2"))
    }

    @Test
    fun ringKeepsVerbatimTextWhileLogFormIsRedacted() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        val event = caption("my number is 5551234567")
        ring.record(event)
        val ringJson = ring.toCanonicalJson()
        val logged = EvenStevenEventJson.toJson(EvenStevenEventSanitizer.redactForLog(event))
        assertTrue("ring keeps the transport copy", ringJson.contains("5551234567"))
        assertFalse("log line never carries it", logged.contains("5551234567"))
    }

    @Test
    fun callId_isBoundedTokenOrUnknown() {
        assertEquals("call-1", EvenStevenEventSanitizer.sanitizeCallId("call-1"))
        assertEquals("abc:123", EvenStevenEventSanitizer.sanitizeCallId("abc:123"))
        assertEquals("unknown", EvenStevenEventSanitizer.sanitizeCallId("has space"))
        assertEquals("unknown", EvenStevenEventSanitizer.sanitizeCallId("quote\"id"))
        assertEquals("unknown", EvenStevenEventSanitizer.sanitizeCallId("x".repeat(65)))
    }

    @Test
    fun reason_isRedactedInLogForm() {
        val event = caption(null, reason = "unavailable_model path=/data/user/0/x")
        val logged = EvenStevenEventJson.toJson(EvenStevenEventSanitizer.redactForLog(event))
        assertFalse(logged.contains("/data/user/0/x"))
    }

    @Test
    fun nonCaptionEvents_passThroughUnchanged() {
        val event = EvenStevenEvent.Mic(1, 2, "incall", muted = true)
        assertSame(event, EvenStevenEventSanitizer.redactForLog(event))
    }
}
