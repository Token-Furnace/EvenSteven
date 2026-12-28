package org.evensteven.phone.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #828: the stack line a crash produces is exactly what R8 `retrace` needs.
 *
 * The frames are synthetic but well-formed, so the JVM can resolve them; the
 * test proves the line format alone is enough for retrace and that nothing else
 * (message, hidden frames) leaks.
 */
class StackLinesRetraceFormatTest {

    private val retraceFrame = Regex(
        "^at [\\w$.<>/@-]{1,300}\\((?:Native [Mm]ethod|Unknown Source|" +
            "[\\w$.-]{1,100}(?::\\d+)?)\\)",
    )

    private val appFrame = Regex(
        "^at (?<cls>[\\w$./]+)\\.(?<meth>\\w+)\\(" +
            "(?<file>[\\w$]+)\\.kt:" +
            "(?<line>\\d+)\\)$",
    )

    @Test
    fun exceptionFramesFollowTheRetraceFormat() {
        val boom = IllegalStateException("SYNTHETIC-PRIVATE-MESSAGE")
        val frames = StackLines.ofThrowable(boom)
        assertTrue(frames.isNotEmpty())
        for (frame in frames) {
            assertTrue("not a retrace frame: $frame", retraceFrame.matches(frame))
        }
        // The top frame is where the exception was created; retrace starts from
        // the first line, so it must be the real top frame, not the exception
        // class and not a message.
        val top = boom.stackTrace.firstOrNull()
        assertNotNull("throwable has no stack trace", top)
        assertEquals("at $top", frames.first())
        assertFalse(frames.any { it.contains("SYNTHETIC-PRIVATE-MESSAGE") })
    }

    @Test
    fun appFramesCarrySourceClassLineAndFile() {
        val boom = IllegalStateException("SYNTHETIC-PRIVATE-MESSAGE")
        boom.stackTrace = arrayOf(
            StackTraceElement("org.evensteven.phone.report.CrashCapture", "install", "CrashCapture.kt", 57),
            StackTraceElement("org.evensteven.phone.ui.MainActivity", "onCreate", "MainActivity.kt", 42),
            StackTraceElement("org.evensteven.phone.report.StackLines", "ofThrowable", "StackLines.kt", 24),
        )
        val frames = StackLines.ofThrowable(boom)
        assertEquals(boom.stackTrace.size, frames.size)
        boom.stackTrace.forEachIndexed { index, element ->
            val frame = frames[index]
            assertEquals("at $element", frame)
            assertTrue(retraceFrame.matches(frame))
            val named = appFrame.find(frame)
            assertNotNull("source class missing: $frame", named)
            assertEquals(element.className, named!!.groups["cls"]!!.value)
            assertEquals(element.methodName, named.groups["meth"]!!.value)
            assertEquals(
                element.fileName?.substringBeforeLast('.'),
                named.groups["file"]!!.value,
            )
            assertEquals(element.lineNumber.toString(), named.groups["line"]!!.value)
        }
        assertFalse(frames.any { it.contains("SYNTHETIC-PRIVATE-MESSAGE") })
    }

    @Test
    fun noExceptionTextEverReachesTheLines() {
        val secrets = listOf("010-555-0147", "alice@example.test", "secret-token", "C0ffee")
        for (secret in secrets) {
            val boom = IllegalStateException("SYNTHETIC-PRIVATE-MESSAGE $secret")
            val lines = StackLines.ofThrowable(boom)
            assertFalse(
                "secret leaked into stack lines: $secret",
                lines.any { it.contains(secret) },
            )
        }
    }
}