package org.evensteven.phone.voicemail

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/** Telus moved the mailbox to another server mid-lifecycle: the new message must stay visible. */
@RunWith(AndroidJUnit4::class)
class VoicemailServerMoveTest {
    private val rig = VoicemailRig()
    private val compose = createEmptyComposeRule()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig).around(compose)

    private val old get() = rig.server
    private val state get() = rig.state
    private fun uids() = state.messages.map { it.uid }.toSet()

    private fun mail(server: ScriptedMailbox, uid: Long, from: String = "5555550123@vvm.example.net", seconds: String = "7", day: Int = 1) {
        server.messages[uid] = Mail(voiceMail(from = from, seconds = seconds), emptyList(), "$day-Dec-2026 10:00:00 +0000")
    }

    private fun statusTo(server: ScriptedMailbox) {
        rig.text(
            "STATUS",
            mapOf(
                "st" to "R", "rc" to "0", "srv" to "127.0.0.1", "ipt" to server.port.toString(),
                "u" to server.user, "pw" to server.password,
            ),
        )
    }

    @Test
    fun serverMoveKeepsTheNewMessageVisibleThroughTheReask() {
        mail(old, 1)
        rig.ready(unencryptedAccepted = true)
        rig.sync()
        val kept = rig.voicemail.store.audio(state.messages.single())!!.readBytes()
        mail(old, 2, from = "5555550124@vvm.example.net", day = 2)
        rig.text("SYNC", mapOf("ev" to "NM"))
        rig.drain()
        assertEquals(setOf(1L, 2L), uids())

        // Telus moved the mailbox: the old server no longer holds it, and a new message waits.
        val moved = ScriptedMailbox()
        try {
            moved.uidValidity = 1_800_000_002L
            old.messages.clear()
            mail(moved, 101, day = 1)
            mail(moved, 102, from = "5555550124@vvm.example.net", day = 2)
            mail(moved, 103, from = "5555550125@vvm.example.net", day = 3)

            // The carrier announces the move with a CHANGED login pointing at the second server.
            statusTo(moved)
            rig.drain()
            assertFalse("consent must be re-asked on a server change", state.unencryptedAccepted)
            assertEquals(VoicemailProblem.NOT_ENCRYPTED, state.problem)
            assertEquals("saved messages stay visible before Continue", setOf(1L, 2L), uids())
            assertEquals("no login before consent", emptyList<String>(), moved.sent("AUTHENTICATE"))

            // Continue: reveal without losing saved messages or re-downloading everything.
            rig.voicemail.acceptUnencrypted()
            rig.drain()
            assertTrue(state.unencryptedAccepted)
            assertNull(state.problem)
            assertEquals("the waiting new message arrived", 3, state.messages.size)
            assertTrue("saved caller kept", state.messages.any { it.caller == "5555550124" })
            val saved = state.messages.single { it.caller == "5555550123" }
            assertArrayEquals("saved recording kept", kept, rig.voicemail.store.audio(saved)!!.readBytes())
            assertEquals("only the waiting new message was fetched", emptyList<String>(), moved.sent("UID FETCH 101 "))
            assertEquals("only the waiting new message was fetched", emptyList<String>(), moved.sent("UID FETCH 102 "))
            assertEquals(1, moved.sent("UID FETCH 103 ").size)
        } finally {
            moved.close()
        }
    }

    @Test
    fun theListStaysVisibleWhileTheReaskWaits() {
        rig.ready(unencryptedAccepted = false)
        rig.voicemail.store.update {
            it.copy(
                messages = listOf(SavedVoicemail(1, "5555550123", 1_000, 7, heard = false, heardNotSent = false, audioFile = "1.amr")),
                problem = VoicemailProblem.NOT_ENCRYPTED,
                lastSyncAtMs = 1,
            )
        }
        ActivityScenario.launch(VoicemailActivity::class.java).use {
            compose.onNodeWithTag("vvm_not_encrypted").assertIsDisplayed()
            compose.onNodeWithTag("vvm_message").assertIsDisplayed()
            compose.onNodeWithTag("vvm_empty").assertDoesNotExist()
            compose.onNodeWithTag("vvm_continue").performClick()
            rig.drain()
            assertTrue(rig.state.unencryptedAccepted)
        }
    }
}
