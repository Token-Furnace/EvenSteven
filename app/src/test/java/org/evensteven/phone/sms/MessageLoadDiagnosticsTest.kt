package org.evensteven.phone.sms

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageLoadDiagnosticsTest {
    private var now = 0L
    private val diagnostics = MessageLoadDiagnostics { now }

    private fun text() = diagnostics.lines().joinToString("\n")

    @Test
    fun `a load that never ends shows its stage, age and progress`() {
        val run = diagnostics.begin()
        run.stage = MessageLoadDiagnostics.Stage.MMS_QUERY
        run.smsRows = 130
        run.mmsTotal = 900
        run.mmsRows = 41
        now = 200_000
        assertTrue(text(), "Still loading: load 1, 200 s, at mms_query, SMS 130, MMS 41 of 900" in text())
    }

    @Test
    fun `a finished load reports duration, rows and threads`() {
        val run = diagnostics.begin()
        run.smsRows = 5
        now = 42
        run.finished(3)
        assertTrue(text(), "Last finished: load 1, 42 ms, SMS 5, MMS 0 of 0, threads 3" in text())
        assertFalse(text(), "Still loading" in text())
    }

    @Test
    fun `failures name the stage and class, never the message`() {
        val run = diagnostics.begin()
        run.stage = MessageLoadDiagnostics.Stage.SMS_QUERY
        run.failed(IllegalStateException("secret +15195550101"))
        run.nullCursor()
        run.aborted(OutOfMemoryError("secret"))
        val text = text()
        assertTrue(text, "load 1 at sms_query: IllegalStateException" in text)
        assertTrue(text, "load 1 at sms_query: null_cursor" in text)
        assertTrue(text, "load 1 at sms_query: OutOfMemoryError" in text)
        assertFalse(text, "secret" in text || "5550101" in text)
        assertFalse(text, "Still loading" in text)
    }

    @Test
    fun `counters and the screen line`() {
        diagnostics.cacheHit()
        diagnostics.roleGateClosed()
        diagnostics.storeChanged()
        diagnostics.onScreen(sim = 4, total = 6, shown = 0, searching = true)
        assertTrue(text(), "cache hits 1, no SMS role 1, store changes 1" in text())
        assertTrue(text(), "Screen: SIM conversations 4, all 6, shown 0, search on" in text())
    }
}
