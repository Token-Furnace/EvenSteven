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
        rig.voicemail.requestDelete(2)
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
        rig.voicemail.markHeard(1)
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

            rig.voicemail.requestDelete(7)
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
}
