package org.evensteven.phone.voicemail

import android.app.Activity
import android.content.Intent
import android.telephony.SubscriptionManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Reply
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

/** The app's voicemail behaviour from the carrier's text to the message list. No SIM needed. */
@RunWith(AndroidJUnit4::class)
class VoicemailStateTest {
    private val rig = VoicemailRig()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig)

    private val server get() = rig.server
    private val state get() = rig.state
    private fun uids() = state.messages.map { it.uid }
    private fun message(uid: Long) = state.messages.single { it.uid == uid }
    private fun audio(uid: Long) = rig.voicemail.store.audio(message(uid))

    private fun mail(uid: Long, vararg flags: String, day: Int = 1) {
        server.messages[uid] = Mail(voiceMail(), flags.toList(), "$day-Dec-2026 10:00:00 +0000")
    }

    private fun consent() {
        rig.voicemail.acceptUnencrypted()
        rig.drain()
    }

    @Test
    fun aStatusForAnotherOrUnknownSimCannotReplaceTheLogin() {
        rig.waiting()
        val reply = mapOf("st" to "R", "rc" to "0", "srv" to "127.0.0.1",
            "ipt" to server.port.toString(), "u" to server.user, "pw" to server.password)
        for (sub in listOf(-1, 2)) {
            rig.text("STATUS", reply, sub)
            assertNull(rig.voicemail.store.readLogin())
            assertEquals(VoicemailPhase.WAITING_FOR_CARRIER, state.phase)
        }
        rig.text("STATUS", reply, 1)
        assertEquals(rig.login(), rig.voicemail.store.readLogin())
    }

    @Test
    fun aReadyStatusSavesTheLoginAndAsksBeforeAnUnencryptedLogin() {
        rig.waiting()
        rig.status()
        assertEquals(VoicemailPhase.READY, state.phase)
        assertEquals(rig.login(), rig.voicemail.store.readLogin())
        assertEquals(VoicemailProblem.NOT_ENCRYPTED, state.problem)
        assertEquals("no login before consent", emptyList<String>(), server.sent("AUTHENTICATE"))
    }

    @Test
    fun afterConsentTheMessagesAreDownloadedNewestFirst() {
        mail(1, "\\UNHEARD", day = 1)
        mail(2, "\\Seen", day = 3)
        mail(3, "\\UNHEARD", day = 2)
        rig.waiting()
        rig.status()
        consent()
        assertNull(state.problem)
        assertEquals(listOf(2L, 3L, 1L), uids())
        assertTrue(message(2).heard)
        assertFalse(message(1).heard)
        assertEquals("5555550123", message(1).caller)
        assertEquals(7, message(1).durationSeconds)
        assertTrue(audio(1)!!.readBytes().decodeToString().startsWith("#!AMR"))
        assertTrue(state.lastSyncAtMs > 0)
        assertFalse(state.syncing)
    }

    @Test
    fun everyRefusalWhileWaitingTurnsItOffAndSaysWhy() {
        val cases = listOf(
            Triple("R", "6", VoicemailProblem.CLIENT_NOT_ACCEPTED),
            Triple("R", "4", VoicemailProblem.NOT_SUBSCRIBED),
            Triple("U", "0", VoicemailProblem.NOT_SUBSCRIBED),
            Triple("B", "0", VoicemailProblem.BLOCKED),
            Triple("R", "3", VoicemailProblem.MAILBOX_NOT_SET_UP),
            Triple("R", "1", VoicemailProblem.CARRIER_ERROR),
            Triple("R", "42", VoicemailProblem.INCOMPLETE_REPLY),
        )
        for ((st, rc, problem) in cases) {
            rig.waiting()
            rig.enable(true)
            rig.status(st, rc)
            assertEquals("st=$st rc=$rc", VoicemailPhase.OFF, state.phase)
            assertEquals("st=$st rc=$rc", problem, state.problem)
            assertFalse(rig.enabled(CarrierVoicemailService::class.java))
            assertFalse(rig.enabled(CarrierDataTextReceiver::class.java))
        }
        assertEquals(0, server.connections.get())
        assertNull(rig.voicemail.store.readLogin())
    }

    @Test
    fun aRefusalWhileReadyKeepsTheMessagesAndTheService() {
        mail(1)
        rig.ready()
        rig.sync()
        rig.status("R", "1")
        assertEquals(VoicemailPhase.READY, state.phase)
        assertEquals(VoicemailProblem.CARRIER_ERROR, state.problem)
        assertEquals(listOf(1L), uids())
    }

    @Test
    fun textsAreIgnoredWhileOff() {
        rig.status()
        rig.text("SYNC", mapOf("ev" to "NM"))
        rig.notice()
        rig.drain()
        assertEquals(VoicemailPhase.OFF, state.phase)
        assertNull(rig.voicemail.store.readLogin())
        assertEquals(0, server.connections.get())
    }

    @Test
    fun otherEventsAndSyncWithoutALoginDoNothing() {
        rig.waiting()
        rig.text("GREETING", mapOf("st" to "R"))
        rig.text(null, emptyMap())
        rig.text("SYNC", mapOf("ev" to "NM"))
        assertEquals(VoicemailPhase.WAITING_FOR_CARRIER, state.phase)
        assertEquals(0, server.connections.get())
    }

    @Test
    fun aSyncTextFetchesWhatIsNewAndDropsWhatIsGone() {
        mail(1)
        rig.ready()
        rig.sync()
        val old = audio(1)!!
        server.messages.remove(1L)
        mail(2)
        rig.text("SYNC", mapOf("ev" to "NM"))
        assertEquals(listOf(2L), uids())
        assertFalse("audio of a removed message is deleted", old.exists())
    }

    @Test
    fun aMessageIsDownloadedOnlyOnce() {
        mail(1)
        rig.ready()
        rig.sync()
        rig.sync()
        assertEquals(1, server.sent("UID FETCH 1 ").size)
    }

    @Test
    fun aMailboxWithoutUnheardFlagsTreatsUnseenAsNew() {
        mail(1)
        mail(2, "\\Seen")
        rig.ready()
        rig.sync()
        assertFalse(message(1).heard)
        assertTrue(message(2).heard)
    }

    @Test
    fun aMessageHeardElsewhereBecomesHeardHere() {
        mail(1, "\\UNHEARD")
        mail(2, "\\UNHEARD")
        rig.ready()
        rig.sync()
        server.messages.getValue(1).flags.remove("\\UNHEARD")
        rig.sync()
        assertTrue(message(1).heard)
        assertFalse(message(2).heard)
    }

    @Test
    fun listeningMarksItAtTheCarrier() {
        mail(1, "\\UNHEARD")
        rig.ready()
        rig.sync()
        rig.voicemail.markHeard(1)
        rig.drain()
        assertTrue(message(1).heard)
        assertFalse(message(1).heardNotSent)
        assertEquals(1, server.sent("UID STORE 1 +FLAGS (\\Seen)").size)
        rig.voicemail.markHeard(1)
        rig.voicemail.markHeard(99)
        rig.drain()
        assertEquals("marked once only", 1, server.sent("UID STORE").size)
    }

    @Test
    fun aMarkMadeWithoutAConnectionIsSentLater() {
        mail(1, "\\UNHEARD")
        rig.ready()
        rig.sync()
        server.script = { if (it == "CAPABILITY") Reply(emptyList(), close = true) else null }
        rig.voicemail.markHeard(1)
        rig.drain()
        assertEquals(VoicemailProblem.CONNECTION, state.problem)
        assertTrue(message(1).heard && message(1).heardNotSent)
        server.script = { null }
        rig.sync()
        assertFalse(message(1).heardNotSent)
        assertTrue("\\Seen" in server.messages.getValue(1).flags)
    }

    @Test
    fun theFirstListingAfterActivationChangesNothingInTheMailbox() {
        mail(1, "\\UNHEARD")
        rig.ready()
        rig.sync()
        rig.voicemail.store.update { s -> s.copy(messages = s.messages.map { it.copy(heard = true, heardNotSent = true) }) }
        rig.voicemail.store.update { it.copy(phase = VoicemailPhase.WAITING_FOR_CARRIER) }
        server.commands.clear()
        rig.status()
        assertEquals(1, server.sent("EXAMINE").size)
        assertEquals(emptyList<String>(), server.sent("SELECT") + server.sent("UID STORE") + server.sent("UID EXPUNGE"))
        assertTrue(message(1).heardNotSent)
        rig.sync()
        assertEquals(1, server.sent("UID STORE 1").size)
        assertFalse(message(1).heardNotSent)
    }

    @Test
    fun deletingAsksTheCarrierFirst() {
        mail(1)
        mail(2)
        rig.ready()
        rig.sync()
        val file = audio(1)!!
        rig.delete(1)
        assertEquals(listOf(2L), uids())
        assertEquals(listOf(2L), server.messages.keys.toList())
        assertFalse(file.exists())
    }

    @Test
    fun aRefusedDeleteKeepsTheLocalCopy() {
        mail(1)
        rig.ready()
        rig.sync()
        server.script = { if (it.startsWith("UID STORE")) Reply(listOf("{tag} NO not allowed")) else null }
        rig.delete(1)
        assertEquals(listOf(1L), uids())
        assertTrue(audio(1)!!.exists())
        assertEquals(VoicemailProblem.CARRIER_ERROR, state.problem)
    }

    @Test
    fun anUndoneDeleteLeavesTheCarrierAlone() {
        mail(1)
        rig.ready()
        rig.sync()
        rig.voicemail.requestDelete(1)
        rig.voicemail.undoDelete(1)
        rig.drain()
        assertTrue(state.pendingDelete.isEmpty())
        assertEquals(emptyList<String>(), server.sent("UID STORE"))
        assertEquals(listOf(1L), uids())
    }

    @Test
    fun aRefusedLoginKeepsTheMessagesAndANewPasswordRecovers() {
        mail(1)
        rig.ready()
        rig.sync()
        val file = audio(1)!!
        assertTrue(rig.voicemail.store.saveLogin(rig.login(password = "outdated")))
        rig.sync()
        assertEquals(VoicemailProblem.LOGIN_REFUSED, state.problem)
        assertEquals(VoicemailPhase.READY, state.phase)
        assertEquals(listOf(1L), uids())
        val downloads = server.sent("UID FETCH 1 ").size
        rig.status()
        rig.drain()
        assertNull(state.problem)
        assertTrue("same server, no new consent", state.unencryptedAccepted)
        assertEquals(downloads, server.sent("UID FETCH 1 ").size)
        assertTrue(file.exists())
    }

    @Test
    fun deletingSomethingUnknownDoesNotConnect() {
        rig.ready()
        rig.delete(5)
        assertEquals(0, server.connections.get())
    }

    @Test
    fun aRebuiltMailboxNeverGetsAnOldNumberDeleted() {
        mail(1)
        rig.ready()
        rig.sync()
        server.uidValidity = 2
        rig.delete(1)
        assertEquals(emptyList<String>(), server.sent("UID STORE"))
        assertEquals(1, server.messages.size)
        assertEquals(listOf(1L), uids())
    }

    @Test
    fun aRebuiltMailboxIsListedAfreshAndOldMarksAreDropped() {
        mail(1, "\\UNHEARD")
        rig.ready()
        rig.sync()
        rig.voicemail.store.update { s -> s.copy(messages = s.messages.map { it.copy(heardNotSent = true) }) }
        server.uidValidity = 2
        server.commands.clear()
        rig.sync()
        assertEquals(emptyList<String>(), server.sent("UID STORE"))
        assertEquals(listOf(1L), uids())
        // The same Message-ID: the recording is kept, not downloaded again.
        assertEquals(0, server.sent("UID FETCH 1 ").size)
    }

    @Test
    fun refusedFetchKeepsTheOldMailboxUntilRetry() =
        checkFailedRebuild(Reply(listOf("{tag} NO unavailable")), VoicemailProblem.CARRIER_ERROR)

    @Test
    fun interruptedFetchKeepsTheOldMailboxUntilRetry() =
        checkFailedRebuild(Reply(emptyList(), close = true), VoicemailProblem.CONNECTION)

    private fun checkFailedRebuild(failure: Reply, expected: VoicemailProblem) {
        mail(1)
        mail(3)
        rig.ready()
        rig.sync()
        val store = rig.voicemail.store
        val oldValidity = store.uidValidity
        val oldAudio = audio(1)!!
        val original = oldAudio.readBytes()
        val oldFiles = oldAudio.parentFile!!.listFiles()!!.toSet()
        val removed = audio(3)!!
        store.update { s ->
            s.copy(
                messages = s.messages.map { it.copy(heard = true, heardNotSent = true) },
                pendingDelete = setOf(1L),
            )
        }
        val cached = state
        val replacement = "#!AMR\n9876543210".toByteArray()
        server.uidValidity = 2
        server.messages.clear()
        server.messages[1] = Mail(voiceMail(audio = replacement), listOf("\\UNHEARD"), "1-Dec-2026 10:00:00 +0000")
        mail(2, "\\UNHEARD") // The old recording under a new UID.
        server.commands.clear()
        server.script = { if (it.startsWith("UID FETCH 2 ")) failure else null }
        rig.sync()

        assertEquals(1, server.sent("UID FETCH 1 ").size)
        assertEquals(1, server.sent("UID FETCH 2 ").size)
        assertEquals(expected, state.problem)
        assertFalse(state.syncing)
        assertEquals(cached.lastSyncAtMs, state.lastSyncAtMs)
        assertEquals(cached.messages, state.messages)
        val reopened = VoicemailStore(rig.context)
        assertEquals(oldValidity, reopened.uidValidity)
        assertEquals(cached.messages, reopened.state.value.messages)
        assertArrayEquals(original, reopened.audio(message(1))!!.readBytes())
        assertTrue(removed.exists())
        assertEquals(oldFiles, oldAudio.parentFile!!.listFiles()!!.toSet())
        assertTrue(state.pendingDelete.isEmpty())

        server.script = { null }
        rig.sync()
        assertNull(state.problem)
        assertEquals(2, server.sent("UID FETCH 1 ").size)
        assertEquals(2, server.sent("UID FETCH 2 ").size)
        assertEquals(setOf(1L, 2L), uids().toSet())
        assertArrayEquals(replacement, audio(1)!!.readBytes())
        assertFalse(oldAudio.exists())
        assertFalse(removed.exists())
        assertFalse(message(1).heard)
        assertTrue(message(2).heard)
        assertFalse(state.messages.any { it.heardNotSent })
        val replaced = VoicemailStore(rig.context)
        assertEquals(2L, replaced.uidValidity)
        assertEquals(state.messages, replaced.state.value.messages)
        rig.sync()
        assertEquals(emptyList<String>(), server.sent("UID STORE") + server.sent("UID EXPUNGE"))
        assertEquals(2, server.sent("UID FETCH 1 ").size)
    }

    @Test
    fun connectionAndServerFailuresAreToldApartAndKeepTheList() {
        mail(1)
        rig.ready()
        rig.sync()
        fun after(problem: VoicemailProblem, script: (String) -> Reply?) {
            server.script = script
            rig.sync()
            assertEquals(problem, state.problem)
            assertFalse(state.syncing)
            assertEquals(listOf(1L), uids())
            assertEquals(VoicemailPhase.READY, state.phase)
        }
        after(VoicemailProblem.CONNECTION) { if (it.startsWith("SELECT")) Reply(listOf("* BYE"), true) else null }
        after(VoicemailProblem.CARRIER_ERROR) { if (it.startsWith("SELECT")) Reply(listOf("{tag} NO broken")) else null }
        after(VoicemailProblem.LOGIN_REFUSED) { if (it.startsWith("AUTHENTICATE")) Reply(listOf("{tag} NO Login failed.")) else null }
        server.script = { null }
        rig.sync()
        assertNull("the problem clears once it works again", state.problem)
    }

    @Test
    fun aServerThatIsNotThereIsAConnectionProblem() {
        rig.ready()
        server.close()
        rig.sync()
        assertEquals(VoicemailProblem.CONNECTION, state.problem)
    }

    @Test
    fun mobileDataOnlyNeverFallsBackToAnotherNetwork() {
        rig.ready()
        // A subscription without any network keeps the cellular request unsatisfiable, so the
        // unavailable callback decides: mobile-only must not fall back to another network.
        rig.voicemail.store.update { it.copy(subscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID) }
        rig.voicemail.useMobileDataOnly(true)
        rig.sync()
        assertEquals(VoicemailProblem.NO_MOBILE_NETWORK, state.problem)
        assertEquals(0, server.connections.get())
        // Working control: without mobile-only the same setup reaches the mailbox over any network.
        rig.voicemail.useMobileDataOnly(false)
        rig.sync()
        assertNull(state.problem)
        assertTrue(server.connections.get() > 0)
    }

    @Test
    fun aMailboxNoticeLooksAtMostOnceInHalfAMinute() {
        rig.ready()
        rig.sync()
        rig.notice()
        assertEquals(1, server.connections.get())
        rig.voicemail.store.update { it.copy(lastSyncAtMs = System.currentTimeMillis() - 31_000) }
        rig.notice()
        assertEquals(2, server.connections.get())
    }

    @Test
    fun aMessageWithoutUsableAudioIsStillListed() {
        server.messages[1] = Mail(voiceMail(type = "audio/qcelp", audio = "unknown sound".toByteArray()))
        rig.ready()
        rig.sync()
        assertNull(message(1).audioFile)
    }

    @Test
    fun amrIsRecognisedUnderAnyLabelAndAMissingRecordingIsFetchedLater() {
        server.messages[1] = Mail(voiceMail(type = "audio/qcelp", audio = "unknown sound".toByteArray()))
        rig.ready()
        rig.sync()
        rig.voicemail.store.update { s -> s.copy(messages = s.messages.map { it.copy(receivedAtMs = System.currentTimeMillis()) }) }
        server.messages[1] = Mail(voiceMail(type = "audio/qcelp"))
        rig.sync()
        assertTrue(message(1).audioFile!!.endsWith(".amr"))
        assertEquals(listOf(1L), uids())
    }

    @Test
    fun aFailedSendTurnsWaitingOff() {
        rig.waiting()
        rig.voicemail
        val seen = CountDownLatch(1)
        val sent = Intent("org.evensteven.phone.voicemail.TEXT_SENT").setPackage(rig.context.packageName)
        rig.context.sendOrderedBroadcast(
            sent, null,
            object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: Intent) = seen.countDown()
            },
            null, Activity.RESULT_CANCELED, null, null,
        )
        assertTrue(seen.await(20, TimeUnit.SECONDS))
        assertEquals(VoicemailPhase.OFF, state.phase)
        assertEquals(VoicemailProblem.TEXT_NOT_SENT, state.problem)
    }

    @Test
    fun turningOffRemovesEverythingFromThePhoneOnly() {
        mail(1)
        rig.ready()
        rig.enable(true)
        rig.sync()
        val file = audio(1)!!
        server.commands.clear()
        rig.voicemail.turnOff()
        rig.drain()
        assertEquals(VoicemailState(), state)
        assertNull(rig.voicemail.store.readLogin())
        assertFalse(file.exists())
        assertFalse(rig.enabled(CarrierVoicemailService::class.java))
        assertFalse(rig.enabled(CarrierDataTextReceiver::class.java))
        assertEquals("the carrier keeps its messages", 1, server.messages.size)
        assertEquals(emptyList<String>(), server.commands.toList())
    }

    /** Holds the voicemail thread inside a sync, the way a slow server does. */
    private fun holdASync(release: CountDownLatch) {
        val holding = CountDownLatch(1)
        server.script = {
            if (it.startsWith("SELECT")) {
                holding.countDown()
                release.await(60, TimeUnit.SECONDS)
                Reply(listOf("{tag} NO later"))
            } else {
                null
            }
        }
        rig.voicemail.refresh()
        assertTrue(holding.await(30, TimeUnit.SECONDS))
    }

    @Test
    fun offIsSavedBeforeTheUserCanLeave() {
        rig.ready()
        val release = CountDownLatch(1)
        try {
            holdASync(release)
            rig.voicemail.turnOff()
            assertEquals(VoicemailPhase.OFF, VoicemailStore(rig.context).state.value.phase)
        } finally {
            release.countDown()
            rig.drain()
        }
    }

    @Test
    fun offIsSavedOnceTheRunningSyncEnds() {
        mail(1)
        rig.ready()
        val release = CountDownLatch(1)
        holdASync(release)
        rig.voicemail.turnOff()
        release.countDown()
        rig.drain()
        assertEquals(VoicemailState(), VoicemailStore(rig.context).state.value)
    }

    @Test
    fun oneBrokenMessageDoesNotHideTheOthers() {
        server.messages[1] = Mail("garbage with no header end".toByteArray())
        mail(2)
        rig.ready()
        rig.sync()
        assertTrue("messages: ${uids()}", 2L in uids())
    }

    @Test
    fun aBrokenMessageLeavesTheAppUsableAndSaysSo() {
        server.messages[1] = Mail("garbage with no header end".toByteArray())
        rig.ready()
        rig.sync()
        assertEquals(VoicemailProblem.CARRIER_ERROR, state.problem)
        assertFalse(state.syncing)
    }

    @Test
    fun anUnfetchableMessageStillListsTheOthersAndSaysSo() {
        mail(1)
        mail(2)
        rig.ready()
        rig.sync()
        server.messages[3] = Mail(voiceMail())
        server.script = { if (it.startsWith("UID FETCH 3 ")) Reply(listOf("{tag} NO unavailable")) else null }
        rig.sync()
        assertEquals(setOf(1L, 2L), uids().toSet())
        assertTrue(audio(1)!!.exists() && audio(2)!!.exists())
        assertEquals(VoicemailProblem.CARRIER_ERROR, state.problem)
        assertFalse(state.syncing)
        server.script = { null }
        rig.sync()
        assertNull(state.problem)
        assertTrue(3L in uids())
    }
}
