package org.evensteven.phone.voicemail

import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.evensteven.phone.R
import org.evensteven.voicemail.testkit.KnownBugRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoicemailScreenTest {
    private val rig = VoicemailRig()
    private val compose = createEmptyComposeRule()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig).around(compose)
    private var activity: ActivityScenario<VoicemailActivity>? = null

    @After fun close() {
        activity?.close()
    }

    private fun open() {
        activity = ActivityScenario.launch(VoicemailActivity::class.java)
        compose.waitForIdle()
    }

    private fun string(id: Int, vararg args: Any) = rig.context.getString(id, *args)
    private fun shown(id: Int) = compose.onNodeWithText(string(id)).assertIsDisplayed()
    private fun openMessage() = compose.onNodeWithTag("vvm_message").performClick()
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun show(vararg messages: SavedVoicemail, problem: VoicemailProblem? = null) {
        rig.ready()
        rig.voicemail.store.update { it.copy(messages = messages.toList(), problem = problem, lastSyncAtMs = 1) }
        open()
    }

    private fun message(uid: Long, caller: String? = "5555550123", file: String? = "$uid.amr") =
        SavedVoicemail(uid, caller, System.currentTimeMillis(), 65, false, false, file)

    @Test
    fun whileOffThereIsNoListAndNoTurnOnWithoutASupportedSim() {
        org.junit.Assume.assumeTrue(rig.voicemail.supportedSim() == null)
        open()
        shown(R.string.vvm_not_supported)
        assertEquals(0, count("vvm_turn_on"))
        assertEquals(0, count("vvm_refresh"))
    }

    @Test
    fun aFreshRequestShowsWaitingWithoutButtons() {
        rig.waiting()
        rig.voicemail.store.update { it.copy(requestedAtMs = System.currentTimeMillis()) }
        open()
        shown(R.string.vvm_waiting)
        compose.onNodeWithText(string(R.string.vvm_send_again)).assertDoesNotExist()
    }

    @Test
    fun aMinuteWithoutAnAnswerOffersToSendAgain() {
        rig.waiting()
        rig.voicemail.store.update { it.copy(requestedAtMs = System.currentTimeMillis() - 61_000) }
        open()
        shown(if (rig.voicemail.samsungVoicemailAppPresent()) R.string.vvm_no_reply_samsung else R.string.vvm_no_reply)
        shown(R.string.vvm_send_again)
    }

    @Test
    fun fullWarningUsesCarrierCountsAndClearsWhenSpaceReturns() {
        rig.ready()
        rig.voicemail.store.update { it.copy(mailboxUsed = 17, mailboxLimit = 17) }
        open()
        compose.onNodeWithTag("vvm_mailbox_full").assertIsDisplayed()
            .assertTextEquals(string(R.string.vvm_mailbox_full, 17, 17))
        rig.voicemail.store.update { it.copy(mailboxUsed = 16) }
        compose.onNodeWithTag("vvm_mailbox_full").assertDoesNotExist()
        rig.drain()
        assertEquals(0, rig.server.connections.get())
    }

    @Test
    fun anEmptyMailboxSaysSo() {
        show()
        shown(R.string.vvm_empty)
    }

    @Test
    fun aMessageShowsCallerAndCanBePlayedAndDeleted() {
        show(message(1))
        compose.onNodeWithText("(555) 555-0123", substring = true).assertIsDisplayed()
        openMessage()
        compose.onNodeWithTag("vvm_play").assertIsDisplayed()
        compose.onNodeWithTag("vvm_delete").assertIsDisplayed()
    }

    @Test
    fun aHiddenCallerAndMissingAudioAreNamed() {
        show(message(1, caller = null, file = null))
        openMessage()
        shown(R.string.vvm_unknown_caller)
        shown(R.string.vvm_no_audio)
        assertEquals(0, count("vvm_play"))
    }

    @Test
    fun playingAMissingFileSaysItFailedAndDoesNotMarkItHeard() {
        show(message(1))
        openMessage()
        compose.onNodeWithTag("vvm_play").performClick()
        shown(R.string.vvm_play_failed)
        assertEquals(false, rig.state.messages.single().heard)
    }

    @Test
    fun deletingNeedsASecondTap() {
        show(message(1))
        openMessage()
        compose.onNodeWithTag("vvm_delete").performClick()
        compose.onNodeWithText(string(R.string.vvm_delete_question)).assertIsDisplayed()
        assertEquals(1, rig.state.messages.size)
        assertEquals(0, rig.server.connections.get())
        compose.onNodeWithText(string(android.R.string.cancel)).performClick()
        compose.onNodeWithText(string(R.string.vvm_delete_question)).assertDoesNotExist()
    }

    @Test
    fun confirmedDeleteHidesTheMessageAndUndoRestoresItWithoutConnecting() {
        show(message(1))
        openMessage()
        compose.onNodeWithTag("vvm_delete").performClick()
        compose.onNodeWithTag("vvm_confirm").performClick()
        compose.onNodeWithTag("vvm_message").assertDoesNotExist()
        assertEquals(setOf(1L), rig.state.pendingDelete)
        compose.onNodeWithTag("vvm_undo").performClick()
        compose.onNodeWithTag("vvm_undo").assertDoesNotExist()
        compose.onNodeWithTag("vvm_message").assertIsDisplayed()
        assertTrue(rig.state.pendingDelete.isEmpty())
        assertEquals(0, rig.server.connections.get())
    }

    @Test
    fun queuedDeleteHasNoPlayOrExpiredUndo() {
        rig.ready()
        rig.voicemail.store.update {
            it.copy(messages = listOf(message(1)), pendingDelete = setOf(1L), lastSyncAtMs = 1)
        }
        open()
        shown(R.string.vvm_empty)
        compose.onNodeWithTag("vvm_message").assertDoesNotExist()
        compose.onNodeWithTag("vvm_undo").assertDoesNotExist()
    }

    @Test
    fun withoutConsentTheWarningIsShownAndContinueIsTheConsent() {
        rig.ready(unencryptedAccepted = false)
        rig.voicemail.store.update { it.copy(problem = VoicemailProblem.NOT_ENCRYPTED) }
        open()
        compose.onNodeWithTag("vvm_not_encrypted").assertIsDisplayed()
        compose.onNodeWithText(string(R.string.vvm_continue)).performClick()
        rig.drain()
        assertTrue(rig.state.unencryptedAccepted)
        assertEquals(1, rig.server.sent("AUTHENTICATE").size)
    }

    @Test
    fun eachProblemHasItsOwnMessage() {
        val expected = mapOf(
            VoicemailProblem.NOT_DEFAULT_DIALER to R.string.vvm_problem_not_default,
            VoicemailProblem.SIM_NOT_FOUND to R.string.vvm_not_supported,
            VoicemailProblem.TEXT_NOT_SENT to R.string.vvm_problem_text_not_sent,
            VoicemailProblem.NOT_SUBSCRIBED to R.string.vvm_problem_not_subscribed,
            VoicemailProblem.BLOCKED to R.string.vvm_problem_blocked,
            VoicemailProblem.CLIENT_NOT_ACCEPTED to R.string.vvm_problem_client,
            VoicemailProblem.MAILBOX_NOT_SET_UP to R.string.vvm_problem_mailbox,
            VoicemailProblem.CARRIER_ERROR to R.string.vvm_problem_carrier,
            VoicemailProblem.INCOMPLETE_REPLY to R.string.vvm_problem_carrier,
            VoicemailProblem.NO_MOBILE_NETWORK to R.string.vvm_problem_mobile,
            VoicemailProblem.CONNECTION to R.string.vvm_problem_connection,
            VoicemailProblem.LOGIN_REFUSED to R.string.vvm_problem_login,
        )
        assertEquals(VoicemailProblem.entries.toSet() - VoicemailProblem.NOT_ENCRYPTED, expected.keys)
        rig.ready()
        open()
        for ((problem, id) in expected) {
            rig.voicemail.store.update { it.copy(problem = problem) }
            compose.waitForIdle()
            compose.onNodeWithTag("vvm_problem").assertTextEquals(string(id))
        }
    }

    /** The wording approved on 27 December (PR 1478 comment). */
    @Test
    fun theWarningIsTheApprovedOne() {
        val text = string(R.string.vvm_not_encrypted_text)
        assertTrue(text, "not EvenSteven's" in text && "On Wi-Fi" in text)
    }

    /** Turning off sends a text to the carrier, which also costs and may affect another app. */
    @Test
    fun turningOffSaysThatATextIsSent() {
        val question = string(R.string.vvm_turn_off_question).lowercase()
        assertTrue(question, "text" in question || "sms" in question)
    }

    @Test
    fun openMessagesTurnWithTheArrowsAndStayWhenANewOneArrives() {
        show(message(1), message(2, caller = "5555550124"))
        compose.onAllNodesWithTag("vvm_message")[0].performClick()
        compose.onNodeWithTag("vvm_position").assertTextEquals(string(R.string.vvm_position, 1, 2))
        compose.onNodeWithTag("vvm_older").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("vvm_position").assertTextEquals(string(R.string.vvm_position, 2, 2))
        rig.voicemail.store.update { it.copy(messages = listOf(message(3, caller = "5555550125")) + it.messages) }
        compose.waitForIdle()
        compose.onNodeWithTag("vvm_position").assertTextEquals(string(R.string.vvm_position, 3, 3))
        assertTrue("reading is not hearing", rig.state.messages.none { it.heard })
        compose.onNodeWithTag("vvm_back").performClick()
        compose.onAllNodesWithTag("vvm_message")[0].assertIsDisplayed()
    }
    private fun silentWav(millis: Int = 300): ByteArray {
        val data = 8_000 * 2 * millis / 1000
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(data)
        return java.io.ByteArrayOutputStream().apply {
            write(header.array())
            write(ByteArray(data))
        }.toByteArray()
    }
    private fun selectSecond(duplicate: Boolean) {
        rig.ready()
        for (uid in listOf(10L, 11L)) {
            val id = if (duplicate) "<same@example.invalid>" else "<$uid@example.invalid>"
            val body = voiceMail(from = "55500000$uid@vvm.example.net", messageId = id,
                audio = silentWav(), type = "audio/wav")
            rig.server.messages[uid] = Mail(body, emptyList(), "${12-uid}-Dec-2026 10:00:00 +0000")
        }
        rig.sync()
        assertEquals(listOf(10L,11L), rig.state.messages.map { it.uid })
        assertTrue(rig.state.messages.none { it.heard })
        assertEquals(if (duplicate) 1 else 2, rig.state.messages.map { it.messageId }.toSet().size)
        open()
        compose.onAllNodesWithTag("vvm_message")[1].performClick()
        compose.waitForIdle()
    }

    @Test fun duplicateSelection() {
        selectSecond(true)
        compose.onNodeWithTag("vvm_position").assertTextEquals(string(R.string.vvm_position, 2, 2))
    }

    private fun confirmSecond(duplicate: Boolean) {
        selectSecond(duplicate)
        compose.onNodeWithTag("vvm_delete").performClick()
        compose.onNodeWithTag("vvm_confirm").performClick()
        val selected = rig.state.pendingDelete
        Thread.sleep(5500)
        rig.drain()
        assertEquals("pending=$selected", setOf(10L), rig.server.messages.keys)
        assertEquals(setOf(11L), selected)
    }
    @Test fun duplicateDelete() = confirmSecond(true)
    @Test fun distinctDelete() = confirmSecond(false)

    private fun playSecond(duplicate: Boolean) {
        selectSecond(duplicate)
        compose.onNodeWithTag("vvm_play").performClick()
        compose.waitUntil(8000) { rig.state.messages.any { it.heard } }
        rig.drain()
        assertEquals("stores=" + rig.server.sent("UID STORE "), listOf(11L), rig.state.messages.filter { it.heard }.map { it.uid })
        assertTrue(rig.server.sent("UID STORE 11 ").isNotEmpty())
    }
    @Test fun duplicateHeard() = playSecond(true)
    @Test fun distinctHeard() = playSecond(false)

    @Test fun staleConfirmationOnReusedUid() {
        rig.ready()
        rig.server.messages[2L] = Mail(voiceMail(), emptyList(), "1-Dec-2026 10:00:00 +0000")
        rig.sync()
        open()
        openMessage()
        compose.onNodeWithTag("vvm_delete").performClick()
        compose.onNodeWithTag("vvm_confirm").assertIsDisplayed()
        val b = ScriptedMailbox()
        try {
            b.uidValidity = 987654322L
            b.messages[2L] = Mail(voiceMail(from = "5550004444@vvm.example.net"), emptyList(), "2-Dec-2026 10:00:00 +0000")
            rig.text("STATUS", mapOf("st" to "R", "rc" to "0", "srv" to "127.0.0.1",
                "ipt" to b.port.toString(), "u" to b.user, "pw" to b.password))
            rig.voicemail.acceptUnencrypted()
            rig.drain()
            assertEquals("5550004444", rig.state.messages.single { it.uid == 2L }.caller)
            compose.waitForIdle()
            if (count("vvm_confirm") == 1) compose.onNodeWithTag("vvm_confirm").performClick()
            val pending = rig.state.pendingDelete
            Thread.sleep(5500)
            rig.drain()
            assertEquals("pending=$pending", setOf(2L), b.messages.keys)
            // The new server has no copy of the message on the screen, so its recording stayed on the
            // phone and the answer is about that one; the message that got its number is not touched.
            assertTrue("pending=$pending", pending.none { it > 0 })
            assertEquals(listOf(2L), rig.state.messages.map { it.uid })
        } finally { b.close() }
    }
}
