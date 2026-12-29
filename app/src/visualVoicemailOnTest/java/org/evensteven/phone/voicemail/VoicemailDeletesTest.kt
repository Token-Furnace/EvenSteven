package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicemailDeletesTest {
    private var state = VoicemailState(
        phase = VoicemailPhase.READY,
        messages = listOf(1L, 2L).map { SavedVoicemail(it, null, 0, 1, false, false, "$it.amr") },
    )
    private val timers = mutableListOf<() -> Unit>()
    private val attempts = mutableListOf<Set<Long>>()
    private val deletes = VoicemailDeletes(
        update = { state = it(state) },
        schedule = { delay, task ->
            assertEquals(5_000L, delay)
            timers.add(task)
        },
        flush = { attempts.add(state.dueDeletes) },
    )

    @Test
    fun redoGetsItsOwnFullWindowAndRepeatedRequestsAreIgnored() {
        deletes.request(1)
        deletes.request(1)
        val first = state.undoWindows.getValue(1)
        deletes.undo(1, first)
        assertTrue(state.pendingDelete.isEmpty())
        deletes.request(1)
        assertEquals(2, timers.size)
        timers.first().invoke()
        deletes.undo(1, first)
        assertTrue(attempts.isEmpty())
        assertTrue(state.dueDeletes.isEmpty())
        timers.last().invoke()
        timers.last().invoke()
        deletes.request(1)
        assertEquals(2, timers.size)
        assertEquals(listOf(setOf(1L)), attempts)
        assertEquals(setOf(1L), state.pendingDelete)
    }

    @Test
    fun onlyExpiredMessagesAreDueAndUndoKeepsTheRecording() {
        deletes.request(3)
        deletes.request(1)
        deletes.request(2)
        assertEquals(2, timers.size)
        timers.first().invoke()
        assertEquals(listOf(setOf(1L)), attempts)
        deletes.undo(2, state.undoWindows.getValue(2))
        timers.last().invoke()
        assertEquals(1, attempts.size)
        assertEquals("2.amr", state.messages.last().audioFile)
        assertEquals(setOf(1L), state.pendingDelete)
    }
}
