package org.evensteven.phone.voicemail

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * Two servers number the same messages differently. A delete, a heard mark, an undo and an audio
 * file must stay attached to the right message across the move; nothing stored under old numbers may
 * be sent to the new server. Made-up contacts and numbers only.
 */
@RunWith(AndroidJUnit4::class)
class VoicemailCrossServerTest {
    private val rig = VoicemailRig()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig)

    private val serverA get() = rig.server
    private val state get() = rig.state
    private fun uids() = state.messages.map { it.uid }

    private fun mail(server: ScriptedMailbox, uid: Long, caller: String, day: Int, secs: String) {
        server.messages[uid] = Mail(
            voiceMail(from = "$caller@vvm.example.net", seconds = secs),
            emptyList(),
            "$day-Dec-2026 10:00:00 +0000",
        )
    }

    private fun moveTo(server: ScriptedMailbox) {
        val done = CountDownLatch(1)
        rig.voicemail.onCarrierText(
            "STATUS",
            mapOf(
                "st" to "R", "rc" to "0", "srv" to "127.0.0.1", "ipt" to server.port.toString(),
                "u" to server.user, "pw" to server.password,
            ),
            done::countDown,
            receivedSubId = 1,
        )
        assertTrue("status handled", done.await(60, TimeUnit.SECONDS))
        rig.drain()
        rig.voicemail.acceptUnencrypted()
        rig.drain()
    }

    @Test
    fun deleteOnServerAThenMoveThenDeleteOnServerBStrikesOnlyTheRightMessage() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        mail(serverA, 3, "5550003333", 3, "9")
        rig.ready()
        rig.sync()
        assertEquals(listOf(3L, 2L, 1L), uids())

        rig.delete(2)
        assertEquals("only the chosen message left server A", setOf(1L, 3L), serverA.messages.keys)
        assertTrue("the delete reached server A", serverA.sent("UID STORE 2").isNotEmpty())

        val serverB = ScriptedMailbox()
        try {
            serverB.uidValidity = 987654321L
            mail(serverB, 5, "5550001111", 1, "7")
            mail(serverB, 7, "5550002222", 2, "5")
            mail(serverB, 9, "5550003333", 3, "9")
            moveTo(serverB)
            rig.sync()
            assertEquals("renumbered on the new server", listOf(9L, 7L, 5L), uids())
            assertEquals("5550002222", state.messages.first { it.uid == 7L }.caller)

            rig.delete(7)
            assertEquals("only the chosen message left server B", setOf(5L, 9L), serverB.messages.keys)
            assertTrue("the delete reached server B by its own number", serverB.sent("UID STORE 7").isNotEmpty())
            assertTrue("no old number was sent to server B", serverB.sent("UID STORE 2").isEmpty())
            assertEquals("server A was not struck again", setOf(1L, 3L), serverA.messages.keys)
        } finally {
            serverB.close()
        }
    }

    @Test
    fun aDeletePendingAcrossTheMoveStrikesTheRightMessageOnTheNewServer() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        mail(serverA, 3, "5550003333", 3, "9")
        rig.ready()
        rig.sync()
        rig.requestDelete(2)
        assertTrue(state.pendingDelete.contains(2L))

        val serverB = ScriptedMailbox()
        try {
            serverB.uidValidity = 987654322L
            mail(serverB, 5, "5550001111", 1, "7")
            mail(serverB, 7, "5550002222", 2, "5")
            mail(serverB, 9, "5550003333", 3, "9")
            moveTo(serverB)
            rig.sync()
            assertTrue("no old number reached server B", serverB.sent("UID STORE 2").isEmpty())
            Thread.sleep(5_500)
            rig.drain()
            assertEquals("the pending delete struck the right message on server B", setOf(5L, 9L), serverB.messages.keys)
            assertEquals("server A was left before the delete was due", setOf(1L, 2L, 3L), serverA.messages.keys)
        } finally {
            serverB.close()
        }
    }

    @Test
    fun heardMarksAudioAndUndoFollowTheRightMessageAcrossTheMove() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        rig.ready()
        rig.sync()
        rig.markHeard(1)
        rig.drain()
        assertTrue("marked at server A", serverA.sent("UID STORE 1").isNotEmpty())
        val oldAudio = rig.voicemail.store.audio(state.messages.first { it.uid == 1L })!!
        assertTrue(oldAudio.exists())

        val serverB = ScriptedMailbox()
        try {
            serverB.uidValidity = 987654323L
            mail(serverB, 5, "5550001111", 1, "7")
            mail(serverB, 7, "5550002222", 2, "5")
            moveTo(serverB)
            rig.sync()
            val moved = state.messages.first { it.caller == "5550001111" }
            assertEquals(5L, moved.uid)
            assertTrue("heard stayed with the recording", moved.heard)
            val audio = rig.voicemail.store.audio(moved)
            assertTrue("audio followed the message", audio != null && audio.exists())
            assertFalse("old server audio retired", oldAudio.exists())
            assertTrue("no old number sent", serverB.sent("UID STORE 1").isEmpty())

            rig.requestDelete(7)
            val window = state.undoWindows[7]
            assertTrue("undo window on the right message", window != null)
            rig.voicemail.undoDelete(7, window)
            rig.drain()
            assertEquals("undo kept the message on server B", setOf(5L, 7L), serverB.messages.keys)
            assertTrue("the message stayed local", state.messages.any { it.uid == 7L })
        } finally {
            serverB.close()
        }
    }

    @Test fun differentMailAtSameSecondSurvivesMove() = collision(false)
    @Test fun matchingMessageIdStillDeletesOnMove() = collision(true)

    private fun collision(same: Boolean) {
        val original = voiceMail(messageId = if (same) id else null)
        serverA.messages[2] = Mail(original, emptyList(), date)
        rig.ready()
        rig.sync()
        rig.requestDelete(2)
        assertTrue(2L in state.pendingDelete)
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654322L
            b.messages[7] = Mail(if (same) original else voiceMail(
                from = "5550002222@vvm.example.net", seconds = "12",
                audio = "#!AMR\nDIFFERENT".toByteArray(), messageId = id), emptyList(), date)
            moveTo(b)
            rig.sync()
            val fetched = b.sent("UID FETCH 7 ").size
            val pending = state.pendingDelete.toSet()
            val caller = state.messages.single().caller
            Thread.sleep(5500)
            rig.drain()
            rig.sync()
            val stores = b.sent("UID STORE 7").size
            val details = "fetched=$fetched pending=$pending caller=$caller stores=$stores left=" + b.messages.keys
            assertEquals(details, !same, 7L in b.messages)
            if (!same) {
                assertTrue(details, fetched > 0 && stores == 0 && pending.isEmpty())
                assertEquals(details, "5550002222", caller)
            }
        } finally {
            b.close()
        }
    }

    /** The same Message-ID with another recording: a waiting delete must not reach it. */
    @Test
    fun aWaitingDeleteComparesTheRecordingEvenWhenTheMessageIdAgrees() {
        serverA.messages[2] = Mail(voiceMail(messageId = id), emptyList(), date)
        rig.ready()
        rig.sync()
        rig.requestDelete(2)
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654324L
            b.messages[7] = Mail(voiceMail(audio = "#!AMR\nDIFFERENT".toByteArray(), messageId = id), emptyList(), date)
            moveTo(b)
            rig.sync()
            Thread.sleep(5_500)
            rig.drain()
            assertEquals("not deleted", setOf(7L), b.messages.keys)
            assertEquals(emptyList<String>(), b.sent("UID STORE 7"))
        } finally {
            b.close()
        }
    }

    /** The new server does not have the message yet: the only recording stays, and later gives way to the copy. */
    @Test
    fun aRecordingWithoutAVerifiedCopyStaysOnThePhone() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        rig.ready()
        rig.sync()
        rig.markHeard(1)
        rig.drain()
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654325L
            mail(b, 7, "5550002222", 2, "5")
            moveTo(b)
            rig.sync()
            val here = state.messages.single { it.caller == "5550001111" }
            assertTrue("kept with a number of its own", here.onlyHere)
            assertTrue("its recording is still there", rig.voicemail.store.audio(here) != null)
            assertEquals(2, state.messages.size)
            rig.sync()
            assertEquals("kept by an ordinary refresh too", 2, state.messages.size)
            assertTrue("no made-up number was sent", b.commands.none { "-1" in it.substringAfter("UID ", "") })

            mail(b, 9, "5550001111", 1, "7")
            rig.sync()
            assertEquals("the copy took its place", listOf(7L, 9L), uids().sorted())
            assertTrue("still heard", state.messages.single { it.uid == 9L }.heard)
        } finally {
            b.close()
        }
    }

    /** A message that is only on the phone can still be deleted, without a word to the server. */
    @Test
    fun aRecordingOnlyOnThePhoneCanBeDeleted() {
        mail(serverA, 1, "5550001111", 1, "7")
        rig.ready()
        rig.sync()
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654326L
            moveTo(b)
            rig.sync()
            val here = state.messages.single()
            val file = rig.voicemail.store.audio(here)!!
            rig.delete(here.uid)
            assertTrue(state.messages.isEmpty())
            assertFalse(file.exists())
            assertEquals(emptyList<String>(), b.sent("UID STORE"))
        } finally {
            b.close()
        }
    }

    private val id = "<x@example.invalid>"
    private val date = "2-Dec-2026 10:00:00 +0000"
    private val other = "#!AMR\nDIFFERENT".toByteArray()

    /** Two messages with one Message-ID: the one the user chose is deleted and marked, not the first. */
    @Test
    fun twoMessagesWithOneMessageIdStayApart() {
        serverA.messages[10] = Mail(voiceMail(messageId = id), emptyList(), date)
        serverA.messages[11] = Mail(voiceMail(messageId = id, audio = other), emptyList(), date)
        rig.ready()
        rig.sync()
        assertEquals("a name for each", 2, state.messages.map { it.key }.toSet().size)
        rig.markHeard(11)
        rig.drain()
        assertEquals(listOf(11L), state.messages.filter { it.heard }.map { it.uid })
        assertEquals(emptyList<String>(), serverA.sent("UID STORE 10"))
        rig.delete(11)
        assertEquals("the chosen one is gone", setOf(10L), serverA.messages.keys)
        assertEquals(listOf(10L), uids())
    }

    /** One of two messages with the same Message-ID waits for its delete, and the new server has only that one. */
    @Test
    fun aSharedMessageIdNeverLendsItsRecordingAcrossTheMove() {
        serverA.messages[10] = Mail(voiceMail(messageId = id), emptyList(), date)
        serverA.messages[11] = Mail(voiceMail(messageId = id, audio = other), emptyList(), date)
        rig.ready()
        rig.sync()
        rig.requestDelete(10)
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654327L
            b.messages[7] = Mail(voiceMail(messageId = id), emptyList(), date)
            moveTo(b)
            rig.sync()
            assertEquals("fetched, not taken from the other", 1, b.sent("UID FETCH 7 ").size)
            assertEquals("the delete went on for its own recording", setOf(7L), state.pendingDelete)
            val kept = state.messages.single { it.onlyHere }
            assertTrue("the other recording stays", other.contentEquals(rig.voicemail.store.audio(kept)!!.readBytes()))
        } finally {
            b.close()
        }
    }

    /** The question "Delete?" is open while the mailbox moves: the answer is about the message on the screen. */
    @Test
    fun anAnswerFromBeforeTheMoveNeverReachesAnotherMessage() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        rig.ready()
        rig.sync()
        val asked = state.messages.single { it.uid == 1L }.key
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654328L
            mail(b, 1, "5550003333", 3, "9")
            mail(b, 2, "5550001111", 1, "7")
            mail(b, 3, "5550002222", 2, "5")
            moveTo(b)
            rig.sync()
            rig.voicemail.requestDelete(asked)
            Thread.sleep(5_500)
            rig.drain()
            assertEquals("the message with that recording, under its new number", setOf(1L, 3L), b.messages.keys)
        } finally {
            b.close()
        }
    }

    /** Back on the first server: recordings that had stayed on the phone find their messages again. */
    @Test
    fun movingThereAndBackLosesNoRecording() {
        mail(serverA, 1, "5550001111", 1, "7")
        mail(serverA, 2, "5550002222", 2, "5")
        rig.ready()
        rig.sync()
        rig.markHeard(1)
        rig.drain()
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654329L
            mail(b, 7, "5550002222", 2, "5")
            moveTo(b)
            rig.sync()
            assertEquals(1, state.messages.count { it.onlyHere })
            moveTo(serverA)
            rig.sync()
            assertEquals(listOf(2L, 1L), uids())
            assertTrue("every recording is there", state.messages.all { rig.voicemail.store.audio(it) != null })
            assertTrue("still heard", state.messages.single { it.uid == 1L }.heard)
        } finally {
            b.close()
        }
    }

    @Test fun duplicateFreshIdDoesNotInheritDelete() {
        val date = "2-Dec-2026 10:00:00 +0000"
        val id = "<duplicate@example.invalid>"
        val original = voiceMail(messageId = id)
        serverA.messages[2] = Mail(original, emptyList(), date)
        rig.ready()
        rig.sync()
        rig.requestDelete(2)
        assertTrue(2L in state.pendingDelete)
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654322L
            b.messages[5] = Mail(voiceMail(from = "5550002222@vvm.example.net", messageId = id), emptyList(), date)
            b.messages[6] = Mail(original, emptyList(), date)
            moveTo(b)
            rig.sync()
            val pending = state.pendingDelete
            Thread.sleep(5500)
            rig.drain()
            rig.sync()
            assertEquals("pending=$pending", setOf(5L, 6L), b.messages.keys)
            assertTrue(pending.isEmpty())
            assertEquals(setOf(5L, 6L), state.messages.map { it.uid }.toSet())
        } finally {
            b.close()
        }
    }
    @Test fun indistinguishableMailDoesNotInheritDelete() {
        val date = "2-Dec-2026 10:00:00 +0000"
        val id: String? = null
        val original = voiceMail(messageId = id)
        serverA.messages[2] = Mail(original, emptyList(), date)
        rig.ready()
        rig.sync()
        rig.requestDelete(2)
        assertTrue(2L in state.pendingDelete)
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654322L
            b.messages[5] = Mail(original, emptyList(), date)
            b.messages[6] = Mail(original, emptyList(), date)
            moveTo(b)
            rig.sync()
            val pending = state.pendingDelete
            Thread.sleep(5500)
            rig.drain()
            rig.sync()
            assertEquals("pending=$pending", setOf(5L, 6L), b.messages.keys)
            assertTrue(pending.isEmpty())
            assertEquals(setOf(5L, 6L), state.messages.map { it.uid }.toSet())
        } finally {
            b.close()
        }
    }

    @Test fun oneHeardCannotExplainTwoUnheardCopies() = moveHeard(1,2,1)
    @Test fun oneToOneRetainsHeard() = moveHeard(1,1,1)
    @Test fun allOldHeardRetainsHeard() = moveHeard(2,1,2)
    @Test fun mixedOldRetainsUnheard() = moveHeard(2,1,1)
    private fun moveHeard(oldCount:Int, newCount:Int, heardCount:Int) {
        val original=voiceMail(messageId=null)
        val date="2-Dec-2026 10:00:00 +0000"
        val unheard=Mail(original,listOf("\\UNHEARD"),date)
        repeat(oldCount) { serverA.messages[2L+it]=unheard }
        rig.ready()
        rig.sync()
        assertEquals(oldCount,state.messages.size)
        assertTrue(state.messages.none{it.heard})
        rig.voicemail.store.update { s -> s.copy(messages=s.messages.mapIndexed { i,m -> m.copy(heard=i<heardCount) }) }
        assertEquals(heardCount,state.messages.count{it.heard})
        val b=ScriptedMailbox()
        try {
            b.uidValidity=987654322L
            repeat(newCount) { b.messages[5L+it]=unheard }
            moveTo(b)
            rig.sync()
            assertEquals(b.messages.keys,uids().toSet())
            val marked=state.messages.filter{it.heard}.map{it.uid}
            assertTrue("old heard=$heardCount new heard=$marked",marked.size<=heardCount)
            if(newCount==1) assertEquals(oldCount==heardCount,marked.isNotEmpty())
        } finally { b.close() }
    }
}
