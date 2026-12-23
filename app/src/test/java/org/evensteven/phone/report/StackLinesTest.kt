package org.evensteven.phone.report

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StackLinesTest {

    @Test
    fun messagesOfTheExceptionAndItsCausesAreNeverCopied() {
        val cause = IllegalArgumentException("sip:alice@192.0.2.7 said: see you at 8, Mom")
        val crash = IllegalStateException("call to +1 902 555 0100 (Jane Roe) failed", cause)

        val lines = StackLines.ofThrowable(crash)

        assertTrue(lines.any { it.contains("StackLinesTest.messagesOfTheException") })
        assertTrue(lines.contains("Caused by: java.lang.IllegalArgumentException"))
        val all = lines.joinToString("\n")
        listOf("alice", "192.0.2.7", "Mom", "902", "0100", "Jane", "see you").forEach {
            assertFalse("$it leaked", all.contains(it))
        }
    }

    @Test
    fun renamedReleaseFramesAreKeptForRetrace() {
        val crash = RuntimeException().apply {
            stackTrace = arrayOf(
                StackTraceElement("a1.b", "c", "SourceFile", 12),
                StackTraceElement("android.os.Looper", "nativePoll", "Looper.java", -2),
            )
        }
        assertEquals(
            listOf("at a1.b.c(SourceFile:12)", "at android.os.Looper.nativePoll(Native Method)"),
            StackLines.ofThrowable(crash),
        )
    }

    @Test
    fun endlessCauseChainAndDeepStackAreBounded() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        val frames = Array(5_000) { StackTraceElement("x.Y", "z", "Y.kt", it) }
        a.stackTrace = frames
        b.stackTrace = frames
        assertEquals(5 * 30 + 4, StackLines.ofThrowable(a).size)
    }

    @Test
    fun anrTraceGivesOnlyTheMainThreadsFrames() {
        val trace = """
            ----- pid 4242 at 2026-12-23 10:00:00.000000000-0400 -----
            Cmd line: org.evensteven.phone

            "Jane Roe worker" prio=5 tid=9 Runnable
              at org.evensteven.phone.Other.work(Other.kt:1)

            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1 ucsCount=0 flags=1 obj=0x72 self=0xb4
              native: #00 pc 0001 /data/app/~~abc==/org.evensteven.phone-xyz==/lib/arm64/libx.so (f+4)
              at org.evensteven.phone.sip.Engine.stop(Engine.kt:77)
              - waiting to lock <0x0f> (a java.lang.Object) held by thread 9
              at java.lang.Thread.sleep(Native method)
              at not a frame, call 902 555 0100

            "Signal Catcher" daemon prio=10 tid=2 Runnable
              at org.evensteven.phone.Late.work(Late.kt:1)
        """.trimIndent()

        assertEquals(
            listOf(
                "at org.evensteven.phone.sip.Engine.stop(Engine.kt:77)",
                "at java.lang.Thread.sleep(Native method)",
            ),
            StackLines.ofAnrTrace(trace.lineSequence()),
        )
    }
}
