package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicemailNoticeTest {
    private var memory = NoticeMemory()
    private var state = VoicemailState(phase = VoicemailPhase.READY, lastSyncAtMs = 1)

    private fun message(n: Long, heard: Boolean = false, uid: Long = n) =
        SavedVoicemail(uid, "555555010$n", n, 7, heard, heardNotSent = false, audioFile = "$n.amr", messageId = "<$n@x>")

    private fun look(vararg messages: SavedVoicemail, screenOpen: Boolean = false, dismissed: Boolean = false): NoticeStep {
        state = state.copy(messages = messages.toList())
        return noticeStep(memory, state, screenOpen, dismissed).also { memory = it.memory }
    }

    private fun NoticeStep.ids() = messages.map { it.key }

    @Test
    fun whatLiesInTheMailboxAtSetupIsNoNews() {
        assertEquals(emptyList<String>(), look(message(1), message(2)).ids())
        val step = look(message(3), message(1), message(2))
        assertEquals(listOf("<3@x>"), step.ids())
        assertTrue(step.fresh)
    }

    @Test
    fun eachMessageMakesASoundOnceAlsoAfterAMoveThatRenumbers() {
        look()
        assertTrue(look(message(1)).fresh)
        assertFalse(look(message(1)).fresh)
        val moved = look(message(1, uid = 44))
        assertFalse(moved.fresh)
        assertEquals(listOf("<1@x>"), moved.ids())
        assertTrue(look(message(2), message(1, uid = 44)).fresh)
    }

    @Test
    fun heardDeletedOrGoneMessagesLeave() {
        look()
        look(message(1), message(2), message(3))
        assertEquals(listOf("<2@x>", "<3@x>"), look(message(1, heard = true), message(2), message(3)).ids())
        state = state.copy(pendingDelete = setOf(2))
        assertEquals(listOf("<3@x>"), look(message(1, heard = true), message(2), message(3)).ids())
        assertEquals(emptyList<String>(), look(message(1, heard = true)).ids())
    }

    @Test
    fun aDismissedNoticeStaysAwayUntilSomethingNewArrives() {
        look()
        look(message(1))
        assertEquals(emptyList<String>(), look(message(1), dismissed = true).ids())
        assertEquals(emptyList<String>(), look(message(1)).ids())
        assertEquals(listOf("<2@x>"), look(message(2), message(1)).ids())
    }

    @Test
    fun theOpenListNeedsNoNotice() {
        look()
        assertFalse(look(message(1), screenOpen = true).fresh)
        assertEquals(emptyList<String>(), look(message(1)).ids())
    }

    @Test
    fun aRunningSyncChangesNothingAndTurningOffForgets() {
        look()
        look(message(1))
        state = state.copy(syncing = true)
        assertEquals(setOf("<1@x>"), look().memory.showing)
        state = state.copy(phase = VoicemailPhase.OFF)
        assertNull(look().memory.known)
    }
}
