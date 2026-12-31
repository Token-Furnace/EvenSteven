package org.evensteven.phone.messaging

import androidx.lifecycle.Lifecycle
import org.evensteven.phone.data.FakePrefs
import org.evensteven.phone.eventlog.messages.ConversationProjection
import org.evensteven.phone.eventlog.messages.UnresolvedSendRow
import org.evensteven.phone.model.SendOutcomeRecord
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.ui.messages.canSeeSendResult
import org.evensteven.phone.ui.messages.MessageStatusKind
import org.evensteven.phone.ui.messages.RegistrationKind
import org.evensteven.phone.ui.messages.toMessageItems
import org.evensteven.phone.ui.messages.toThreadListItemUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Properties

class OpenedSendsTest {
    private val send = SendOutcomeRecord("a", VoipMessageStatus.FAILED, VoipMessageTransport.SIP_SIMPLE)
    private val reply = ConversationProjection(
        threadKey = "t", accountId = "account", remoteAddress = "p", remoteDisplayName = "P",
        body = "reply", timestampMs = 200, transport = "SIP_SIMPLE", unreadCount = 1,
        id = "b", status = "RECEIVED", direction = "INCOMING",
        earlierId = "a", earlierStatus = "FAILED", earlierTransport = "SIP_SIMPLE", sendCount = 1,
    )

    private fun SendOutcomeRecord.row() = UnresolvedSendRow(id, status.name, transport.name)

    @get:Rule val temp = TemporaryFolder()

    private fun listMark(store: OpenedSends, row: ConversationProjection = reply) =
        VoipConversation(
            row.threadKey, row.accountId, row.remoteAddress, row.remoteDisplayName,
            row.body, row.timestampMs, row.unreadCount, send.transport, row.id,
            VoipMessageStatus.valueOf(row.status), VoipMessageDirection.valueOf(row.direction),
            store.earlierProblem(row) { error("one failure needs no second query") },
        ).toThreadListItemUi("line", RegistrationKind.REGISTERED).sendMark

    @Test
    fun newerTextAloneCannotRemoveFailureAcrossRestart() {
        // Recreate the preferences and the store with only persisted key/value data.
        val file = temp.newFile()
        var prefs = FakePrefs()
        fun restart(): OpenedSends {
            file.outputStream().use { out ->
                Properties().apply { prefs.all.forEach { (k, v) -> setProperty(k, v as String) } }.store(out, null)
            }
            val saved = Properties().apply { file.inputStream().use { load(it) } }
            prefs = FakePrefs(saved.stringPropertyNames().associateWithTo(mutableMapOf<String, Any?>()) { saved.getProperty(it) })
            return OpenedSends(prefs)
        }
        assertEquals("a", listMark(OpenedSends(prefs))?.messageId)
        assertEquals("a", listMark(restart(), reply.copy(id = "c"))?.messageId)
        assertTrue(restart().recordVisit(listOf(send.row())))
        assertNull(listMark(restart()))
        assertFalse(restart().recordVisit(listOf(send.row())))
        restart().forget(send.id) // provider Retry keeps the ID
        assertEquals("a", listMark(restart())?.messageId)
    }

    @Test
    fun openingOnlyClearsTheListMarkAndKeepsThreadStatusReasonAndRetry() {
        for ((status, expected) in listOf(
            VoipMessageStatus.FAILED to MessageStatusKind.FAILED,
            VoipMessageStatus.REJECTED to MessageStatusKind.REJECTED,
            VoipMessageStatus.UNKNOWN to MessageStatusKind.UNKNOWN,
        )) {
            val store = OpenedSends(FakePrefs())
            val row = reply.copy(earlierStatus = status.name)
            val failure = VoipMessage(
                id = "a", threadKey = "t", accountId = "account", remoteAddress = "p",
                remoteDisplayName = "P", body = "fixture", direction = VoipMessageDirection.OUTGOING,
                status = status, errorDetail = "fixture reason",
            )
            val messages = listOf(failure, failure.copy(
                id = "b", direction = VoipMessageDirection.INCOMING,
                body = "reply", status = VoipMessageStatus.RECEIVED, errorDetail = "",
            ))
            val before = messages.toMessageItems().first()
            assertEquals(expected, listMark(store, row)?.status)
            store.recordVisit(listOf(send.copy(status = status).row()))
            assertNull(listMark(store, row))
            val after = messages.toMessageItems().first()
            assertEquals(before, after)
            assertEquals(expected, after.status)
            assertEquals("fixture reason", after.visibleErrorDetail)
            assertEquals(status != VoipMessageStatus.UNKNOWN, after.canRetry)
        }
    }

    @Test
    fun anotherFailureEvenWithTheSameResultBringsTheMarkBack() {
        val store = OpenedSends(FakePrefs())
        store.recordVisit(listOf(send.row()))
        assertNull(listMark(store))
        assertEquals("new", listMark(store, reply.copy(earlierId = "new"))?.messageId)
    }

    @Test
    fun newestFailureStillShowsAfterOpeningAndAChangedOutcomeNeedsAnotherVisit() {
        val store = OpenedSends(FakePrefs())
        store.recordVisit(listOf(send.row()))
        val newest = VoipConversation(
            "t", "account", "p", "P", "message", 100, 0, send.transport,
            send.id, send.status, VoipMessageDirection.OUTGOING,
        )
        assertEquals(send, newest.unresolvedSend())
        assertNull(store.earlierProblem(reply) { error("single failure") })
        val changed = reply.copy(earlierStatus = "REJECTED")
        assertEquals(VoipMessageStatus.REJECTED, store.earlierProblem(changed) { emptyList() }?.status)
    }

    @Test
    fun secondFailureIsNotHiddenBehindOneAlreadyOpened() {
        val store = OpenedSends(FakePrefs())
        store.recordVisit(listOf(send.row()))
        val older = UnresolvedSendRow("earlier", "UNKNOWN", "VOIP_SMS_GATEWAY")
        val result = store.earlierProblem(reply.copy(sendCount = 2)) {
            listOf(UnresolvedSendRow("a", "FAILED", "SIP_SIMPLE"), older)
        }
        assertEquals("earlier", result?.id)
        assertEquals(VoipMessageStatus.UNKNOWN, result?.status)
    }

    @Test
    fun oneVisitAcknowledgesBothFailuresButNewestStaysMarkedUntilReply() {
        checkTwoFailures(olderFailedAtVisit = true)
    }

    @Test
    fun olderSendSettlingAfterTheVisitStillShowsAfterReply() {
        checkTwoFailures(olderFailedAtVisit = false)
    }

    private fun checkTwoFailures(olderFailedAtVisit: Boolean) {
        for (transport in listOf(VoipMessageTransport.SIP_SIMPLE, VoipMessageTransport.VOIP_SMS_GATEWAY)) {
            val a = send.copy(transport = transport)
            val b = SendOutcomeRecord("b", VoipMessageStatus.REJECTED, transport)
            val both = listOf(b.row(), a.row())
            val store = OpenedSends(FakePrefs())
            val atVisit = if (olderFailedAtVisit) both else listOf(b.row())
            assertTrue(store.recordVisit(atVisit))
            assertFalse(store.recordVisit(atVisit))

            val newest = VoipConversation(
                "t", "account", "p", "P", "second", 200, 0, transport,
                b.id, b.status, VoipMessageDirection.OUTGOING,
            )
            fun mark(thread: VoipConversation) = thread.toThreadListItemUi("line", RegistrationKind.REGISTERED).sendMark
            assertEquals("b", mark(newest)?.messageId)
            val c = reply.copy(
                id = "c", transport = transport.name, earlierId = b.id,
                earlierStatus = b.status.name, earlierTransport = transport.name, sendCount = 2,
            )
            val afterReply = newest.copy(
                lastMessageId = c.id, lastMessagePreview = c.body,
                lastMessageDirection = VoipMessageDirection.INCOMING,
                lastMessageStatus = VoipMessageStatus.RECEIVED,
                earlierSend = store.earlierProblem(c) { both },
            )
            if (olderFailedAtVisit) {
                assertNull(mark(afterReply))
            } else {
                assertEquals("a", mark(afterReply)?.messageId)
                assertEquals(MessageStatusKind.FAILED, mark(afterReply)?.status)
            }
        }
    }

    @Test
    fun onlyTheUnlockedForegroundConversationAcknowledgesAnOutcome() {
        assertTrue(canSeeSendResult(Lifecycle.State.RESUMED, interactive = true, locked = false, covered = false))
        assertFalse(canSeeSendResult(Lifecycle.State.STARTED, interactive = true, locked = false, covered = false))
        assertFalse(canSeeSendResult(Lifecycle.State.CREATED, interactive = true, locked = false, covered = false))
        assertFalse(canSeeSendResult(Lifecycle.State.RESUMED, interactive = true, locked = true, covered = false))
        assertFalse(canSeeSendResult(Lifecycle.State.RESUMED, interactive = false, locked = false, covered = false))
    }

    /** One look at the open conversation, as MessageThreadSheet does it. */
    private fun look(store: OpenedSends, covered: Boolean) {
        if (canSeeSendResult(Lifecycle.State.RESUMED, interactive = true, locked = false, covered = covered)) {
            store.recordVisit(listOf(send.row()))
        }
    }

    @Test
    fun aFailureUnderAPopUpStaysMarkedAcrossRestartUntilTheConversationIsUncovered() {
        val prefs = FakePrefs()
        look(OpenedSends(prefs), covered = true)
        // Left while covered; a new store on the same data stands for the restarted app.
        assertEquals("a", listMark(OpenedSends(prefs))?.messageId)
        look(OpenedSends(prefs), covered = false)
        assertNull(listMark(OpenedSends(prefs)))
    }

    @Test
    fun theHeldTextPopUpAndItsReportCoverTheOpenConversation() {
        fun source(path: String) = listOf("src/main/java/", "app/src/main/java/")
            .map { java.io.File(it + path) }.first { it.exists() }.readText()
        val main = source("org/evensteven/phone/ui/MainActivity.kt")
        assertTrue(main.contains("covered = heldRow != null || showReportHeld,"))
        // `covered` is a key: closing the last pop-up looks again.
        assertTrue(source("org/evensteven/phone/ui/messages/MessagesTab.kt").contains(
            "LaunchedEffect(conversation.threadKey, problem, messages, lifecycleState, covered)"))
    }
}
