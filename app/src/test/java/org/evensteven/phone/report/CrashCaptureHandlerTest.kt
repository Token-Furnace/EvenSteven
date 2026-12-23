package org.evensteven.phone.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashCaptureHandlerTest {

    private fun fakeRecord(nowMs: Long, throwable: Throwable) = CrashRecord(
        buildVersion = "1.1.9-dev",
        buildCode = 12,
        apiLevel = 35,
        errorClassSimpleName = throwable.javaClass.simpleName,
        errorClassPackage = throwable.javaClass.getPackage()?.name ?: "",
        frames = listOf("org.evensteven.phone.ui.MainActivity.onCreate"),
        timestampMs = nowMs,
        crashLoopCounter = 1,
    )

    @Test
    fun handlerWritesAllowlistOnlyRecordAndChainsPrevious() {
        val written = mutableListOf<CrashRecord>()
        var prevCalled = 0
        val prevThread = Thread.currentThread()
        val boom = RuntimeException("SECRET-MESSAGE-NOT-ALLOWED")
        val prev = Thread.UncaughtExceptionHandler { t, e ->
            prevCalled++
            assertEquals(prevThread, t)
            assertEquals(boom, e)
        }
        var prompted = false
        val handler = CrashCapture.CaptureHandler(
            prev = prev,
            writeRecord = { written.add(it); true },
            setPending = { prompted = true },
            shouldPrompt = { true },
            buildRecord = { nowMs, th -> fakeRecord(nowMs, th) },
        )
        handler.uncaughtException(prevThread, boom)

        assertEquals(1, written.size)
        assertEquals(1, prevCalled)
        assertTrue(prompted)
        val record = written.first()
        assertEquals("RuntimeException", record.errorClassSimpleName)
        assertEquals("java.lang", record.errorClassPackage)
        assertEquals("1.1.9-dev", record.buildVersion)
        assertEquals(12, record.buildCode)
        assertEquals(35, record.apiLevel)
        assertEquals(1, record.crashLoopCounter)
        assertFalse(record.errorClassSimpleName.contains("SECRET-MESSAGE-NOT-ALLOWED"))
        assertTrue(record.frames.all { !it.contains("SECRET-MESSAGE-NOT-ALLOWED") })
        assertTrue(record.frames.all { it.startsWith("org.evensteven.") })
        assertTrue(record.frames.all { !it.contains(" ") })
    }

    @Test
    fun suppressedCrashLoopDoesNotPrompt() {
        var prompted = false
        val handler = CrashCapture.CaptureHandler(
            prev = null,
            writeRecord = { true },
            setPending = { prompted = true },
            shouldPrompt = { false },
            buildRecord = { nowMs, th -> fakeRecord(nowMs, th) },
        )
        handler.uncaughtException(Thread.currentThread(), RuntimeException("x"))
        assertFalse(prompted)
    }

    @Test
    fun captureFailureStillChainsPreviousHandler() {
        var prevCalled = 0
        val prev = Thread.UncaughtExceptionHandler { _, _ -> prevCalled++ }
        val handler = CrashCapture.CaptureHandler(
            prev = prev,
            writeRecord = { throw IllegalStateException("storage broken") },
            setPending = { },
            shouldPrompt = { true },
            buildRecord = { _, _ -> throw OutOfMemoryError("boom") },
        )
        handler.uncaughtException(Thread.currentThread(), RuntimeException("y"))
        assertEquals(1, prevCalled)
    }

    @Test
    fun optedOutRecordsNothingButStillChains() {
        var touched = false
        var chained = false
        CrashCapture.CaptureHandler(
            prev = { _, _ -> chained = true },
            enabled = { false },
            writeRecord = { touched = true; true },
            setPending = { touched = true },
            shouldPrompt = { true },
            buildRecord = { nowMs, th -> fakeRecord(nowMs, th) },
        ).uncaughtException(Thread.currentThread(), RuntimeException("x"))
        assertFalse(touched)
        assertTrue(chained)
    }
}
