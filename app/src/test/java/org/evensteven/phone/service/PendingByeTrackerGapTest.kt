package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.reflect.Method

/**
 * Gap detector for the in-progress #1227 tracker.
 *
 * `PendingByeTracker` is internal, and the fix is not part of the clean HEAD
 * checkout, so this test loads it reflectively and skips when the class is
 * absent. With the fix applied it runs the tracker cases and deliberately
 * fails the ones the current 90 s in-memory tracker does not cover: a 10
 * minute outage, a process restart, and cancellation when the call recovers
 * before the retry. Those failures are the specification, not test bugs.
 *
 * The production fix must either extend this tracker or replace it with a
 * persistent/event-driven equivalent; do not make these assertions weaker to
 * make the suite green.
 */
class PendingByeTrackerGapTest {

    private fun trackerOrSkip(): Any {
        val clazz = try {
            Class.forName("org.evensteven.phone.service.PendingByeTracker")
        } catch (_: ClassNotFoundException) {
            // The in-progress #1227 fix is not in this checkout: skip, don't fail.
            assumeTrue(false)
            return Any()
        }
        return clazz.getConstructor().newInstance()
    }

    private fun findMethod(tracker: Any, name: String, vararg types: Class<*>): Method {
        val method = tracker.javaClass.methods.firstOrNull {
            it.name == name && it.parameterTypes.contentEquals(types)
        } ?: error("PendingByeTracker.$name${types.joinToString("/", "(", ")")} not found")
        method.setAccessible(true)
        return method
    }

    private fun record(tracker: Any, callId: String, accountId: String, nowMs: Long) {
        findMethod(
            tracker,
            "record",
            String::class.java,
            String::class.java,
            Long::class.javaPrimitiveType!!,
        ).invoke(tracker, callId, accountId, nowMs)
    }

    @Suppress("UNCHECKED_CAST")
    private fun due(tracker: Any, accountId: String, nowMs: Long): List<String> {
        val result = findMethod(
            tracker,
            "dueForRegistration",
            String::class.java,
            Long::class.javaPrimitiveType!!,
        ).invoke(tracker, accountId, nowMs)
        return result as List<String>
    }

    private fun hasPending(tracker: Any, callId: String): Boolean {
        val result = findMethod(tracker, "hasPending", String::class.java).invoke(tracker, callId)
        return result as Boolean
    }

    @Test
    fun trackerRetriesOwedByeOnReregistration() {
        val tracker = trackerOrSkip()
        record(tracker, "call-a", "acct-1", 0L)

        assertEquals(listOf("call-a"), due(tracker, "acct-1", 30_000L))
        // Single-shot: a second registration does not re-send the same BYE.
        assertEquals(emptyList<String>(), due(tracker, "acct-1", 31_000L))
    }

    @Test
    fun trackerDoesNotRetryAnActiveSecondCall() {
        val tracker = trackerOrSkip()
        record(tracker, "call-a", "acct-1", 0L)
        // call-b is a second active call that never went offline; it must not
        // be in the owed set and must not be ended by the retry.
        assertEquals(listOf("call-a"), due(tracker, "acct-1", 30_000L))
        assertFalse("the active second call must not be owed", hasPending(tracker, "call-b"))
    }

    @Test
    fun trackerStillOwedAfterTenMinutesOffline() {
        val tracker = trackerOrSkip()
        record(tracker, "call-10min", "acct-1", 0L)

        assertEquals(
            "the owed BYE must survive a 10-minute server outage (current WINDOW_MS is 90 s)",
            listOf("call-10min"),
            due(tracker, "acct-1", 10 * 60_000L),
        )
    }

    @Test
    fun trackerPersistsAcrossProcessRestart() {
        val beforeRestart = trackerOrSkip()
        record(beforeRestart, "call-restart", "acct-1", 0L)

        // New process => new tracker instance. Production must persist pending
        // BYEs (or restore them into the new coordinator/engine).
        val afterRestart = trackerOrSkip()
        assertEquals(
            "PendingByeTracker must be persisted/restored across an app restart",
            listOf("call-restart"),
            due(afterRestart, "acct-1", 60_000L),
        )
    }

    @Test
    fun trackerCancelsByeWhenCallRecoveredBeforeRetry() {
        val tracker = trackerOrSkip()
        record(tracker, "call-a", "acct-1", 0L)

        val cancel = findMethod(tracker, "cancel", String::class.java)
        cancel.invoke(tracker, "call-a")

        assertEquals(emptyList<String>(), due(tracker, "acct-1", 10 * 60_000L))
    }

    @Test
    fun trackerRecordsLocalHangupAsOwed() {
        val tracker = trackerOrSkip()
        // The tracker operation for a user hangup is the same record() the
        // production path must call; ByeRetryWiringTest pins that call site.
        record(tracker, "call-a", "acct-1", 0L)

        assertEquals(listOf("call-a"), due(tracker, "acct-1", 30_000L))
    }
}