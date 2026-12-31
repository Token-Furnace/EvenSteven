package org.evensteven.phone.messaging

import java.io.File
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1624: which unsent internet texts give a notice, and which do not. */
class UnsentTextNoticesTest {

    /** The thread on screen; null = the app is in the background or stopped. */
    private var open: String? = null
    private val events = mutableListOf<String>()
    private val waiting = mutableListOf<() -> Unit>()
    private val rows = HashMap<String, VoipMessage>()
    /** The contact name of the last notice is found; its change waits like other work. */
    private var nameFound: () -> Unit = {}
    private var notices = newRun()

    private fun newRun() = UnsentTextNotices(
        openThread = { open },
        later = { waiting += it },
        show = { m, unconfirmed, ifCurrent ->
            events += (if (unconfirmed) "not confirmed " else "not sent ") + m.id
            nameFound = { ifCurrent { events += "name ${m.id}" } }
        },
        clear = { m -> events += "clear ${m.id}" },
    )

    private fun runWaiting() {
        val now = waiting.toList()
        waiting.clear()
        now.forEach { it() }
    }

    private fun send(
        id: String,
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
        status: VoipMessageStatus = VoipMessageStatus.SENDING,
        thread: String = "thread",
    ) {
        val row = VoipMessage(
            id = id, threadKey = thread, accountId = "line", remoteAddress = "2000@pbx.example",
            remoteDisplayName = "2000", body = "hello", direction = VoipMessageDirection.OUTGOING,
            status = status, transport = transport, timestampMs = 1,
        )
        rows[id] = row
        notices.stored(row)
    }

    /** What the repository does for a change that the outcome rules allow. */
    private fun write(id: String, next: VoipMessageStatus) {
        val before = rows.getValue(id)
        rows[id] = before.copy(status = next)
        notices.changed(before, next)
    }

    /** An engine verdict on a SIP text, through the real outcome rules. */
    private fun verdict(id: String, outcome: SipMessageOutcomePolicy.Outcome) {
        SipMessageOutcomePolicy.decide(rows.getValue(id).status, outcome)?.let { write(id, it.status) }
    }

    private fun shown(): List<String> {
        runWaiting()
        return events
    }

    @Test
    fun aFailedTextGivesOneNotice() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        assertEquals(listOf("not sent a"), shown())
    }

    @Test
    fun aRejectedTextGivesOneNoticeAlsoWhenTheProvidersWordsComeLater() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Refused(""))
        verdict("a", SipMessageOutcomePolicy.Outcome.Refused("Blocked"))
        assertEquals(listOf("not sent a"), shown())
    }

    @Test
    fun aTextWithoutAnyAnswerGivesOneNotConfirmedNotice() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        assertEquals(listOf("not confirmed a"), shown())
    }

    @Test
    fun anAcceptedTextGivesNone() {
        send("sip")
        verdict("sip", SipMessageOutcomePolicy.Outcome.Accepted)
        verdict("sip", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        send("provider", VoipMessageTransport.VOIP_SMS_GATEWAY)
        write("provider", VoipMessageStatus.SENT)
        write("provider", VoipMessageStatus.DELIVERED)
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aProviderTextFollowsTheSameRules() {
        for ((id, status) in listOf(
            "f" to VoipMessageStatus.FAILED, "r" to VoipMessageStatus.REJECTED, "u" to VoipMessageStatus.UNKNOWN,
        )) {
            send(id, VoipMessageTransport.VOIP_SMS_GATEWAY)
            write(id, status)
        }
        assertEquals(listOf("not sent f", "not sent r", "not confirmed u"), shown())
    }

    @Test
    fun aLongTextGivesOneNoticeForAllItsPieces() {
        val id = SipMessageOutcomePolicy.PIECES_ROW_PREFIX + "1"
        send(id, status = VoipMessageStatus.QUEUED)
        for (next in listOf(VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING, VoipMessageStatus.FAILED, VoipMessageStatus.FAILED)) {
            SipMessageOutcomePolicy.decidePieces(rows.getValue(id).status, next, "1 of 2")?.let { write(id, it.status) }
        }
        assertEquals(listOf("not sent $id"), shown())
    }

    @Test
    fun aConversationOnScreenGivesNoneButAnotherOneDoes() {
        open = "thread"
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        send("b", thread = "other")
        verdict("b", SipMessageOutcomePolicy.Outcome.Failed("404"))
        assertEquals(listOf("not sent b"), shown())
    }

    @Test
    fun theConversationCountsAsItIsWhenTheNoticeIsDue() {
        open = "thread"
        send("left")
        verdict("left", SipMessageOutcomePolicy.Outcome.Failed("404"))
        open = null // Home, before the notice ran
        assertEquals(listOf("not sent left"), shown())
        events.clear()
        send("opened")
        verdict("opened", SipMessageOutcomePolicy.Outcome.Failed("404"))
        open = "thread"
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aStoppedAppGivesANotice() {
        open = "thread"
        send("a")
        open = null // OpenConversationNoticeWiringTest: leaving the screen clears the key
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        assertEquals(listOf("not sent a"), shown())
    }

    /** A text that the last run of the app left behind with [status]. */
    private fun fromLastRun(id: String, status: VoipMessageStatus) {
        send(id, VoipMessageTransport.VOIP_SMS_GATEWAY)
        rows[id] = rows.getValue(id).copy(status = status)
        notices = newRun()
    }

    @Test
    fun aRefusalThatArrivesAfterARestartGivesExactlyOneNotice() {
        val before = listOf(VoipMessageStatus.SENDING, VoipMessageStatus.SENT, VoipMessageStatus.UNKNOWN)
        for (status in before) {
            events.clear()
            fromLastRun("old", status)
            write("old", VoipMessageStatus.REJECTED)
            write("old", VoipMessageStatus.REJECTED) // the same report again, with words
            write("old", VoipMessageStatus.FAILED)
            assertEquals("$status", listOf("not sent old"), shown())
        }
        events.clear()
        open = "thread"
        fromLastRun("old", VoipMessageStatus.SENT)
        write("old", VoipMessageStatus.REJECTED)
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aTextAlreadyUnsentAtTheStartGivesNone() {
        for (status in listOf(VoipMessageStatus.FAILED, VoipMessageStatus.REJECTED, VoipMessageStatus.UNKNOWN)) {
            fromLastRun("old", status)
            write("old", status) // the server repeats its report
        }
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun aTextThatTheAppItselfMarksNotConfirmedAtTheStartGivesNoneUntilItIsRetried() {
        fromLastRun("old", VoipMessageStatus.SENDING)
        ProviderSendAttempts({ rows[it]?.status }, { id, status, _ -> write(id, status) })
            .breakOff("old", mayHaveLeft = true, ProviderSendAttempts.NO_SOURCE)
        assertEquals(VoipMessageStatus.UNKNOWN, rows.getValue("old").status)
        assertEquals(emptyList<String>(), shown())
        write("old", VoipMessageStatus.SENDING)
        write("old", VoipMessageStatus.UNKNOWN)
        assertEquals(listOf("not confirmed old"), shown())
    }

    /**
     * The app died before it handed the text over. After the restart it sends the text itself,
     * and its own check refuses it before any request: it did not leave, and nobody was told.
     */
    @Test
    fun anOldTextThatTheAppCannotSendAfterARestartGivesOneNotice() {
        fromLastRun("old", VoipMessageStatus.SENDING)
        val notSetUp = VoipMsDirectPort(VoipMsDirectConfig(token = ""))
        val port = object : ProviderMessagePort by notSetUp {
            override fun fetch(cursor: String): ProviderFetch = ProviderFetch.Unavailable("test")
        }
        val store = object : ProviderMessageStore {
            override fun cursor() = ""
            override fun saveCursor(cursor: String) = Unit
            override fun historyDone() = true
            override fun markHistoryDone() = Unit
            override fun addIncoming(message: ProviderIncoming, firstSync: Boolean) = false
            override fun announce(message: ProviderIncoming) = Unit
            override fun status(clientRef: String) = rows[clientRef]?.status
            override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) = write(clientRef, status)
            override fun unanswered() = rows.values.filter { it.status == VoipMessageStatus.SENDING }
                .map { ProviderOutgoing(it.id, "9025550100", it.body, emptyList()) }
            override fun missingMedia() = emptyList<ProviderMediaRef>()
            override fun saveMedia(ref: String, bytes: ByteArray) = Unit
        }
        repeat(2) { ProviderMessageSync(port, store).run() }
        assertEquals(VoipMessageStatus.REJECTED, rows.getValue("old").status)
        assertEquals(listOf("not sent old"), shown())
    }

    @Test
    fun aRetryThatFailsAgainGivesANewNotice() {
        send("a", VoipMessageTransport.VOIP_SMS_GATEWAY)
        write("a", VoipMessageStatus.REJECTED)
        shown()
        write("a", VoipMessageStatus.SENDING)
        shown()
        write("a", VoipMessageStatus.REJECTED)
        assertEquals(listOf("not sent a", "clear a", "not sent a"), shown())
    }

    @Test
    fun acceptedBeforeTheNoticeIsDueGivesNoneAtAll() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        verdict("a", SipMessageOutcomePolicy.Outcome.Accepted)
        assertEquals(emptyList<String>(), shown().filterNot { it == "clear a" })
    }

    @Test
    fun acceptedAfterTheNoticeTakesItAwayAndALateNameDoesNotBringItBack() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        assertEquals(listOf("not confirmed a"), shown())
        nameFound() // the change waits, then the text is accepted
        verdict("a", SipMessageOutcomePolicy.Outcome.Accepted)
        assertEquals(listOf("not confirmed a", "clear a"), shown())
        nameFound()
        assertEquals(listOf("not confirmed a", "clear a"), shown())
    }

    @Test
    fun aNoticeThatStillHoldsGetsItsName() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        shown()
        nameFound()
        assertEquals(listOf("not sent a", "name a"), shown())
    }

    @Test
    fun aRefusalBeforeTheNoticeIsDueShowsOnlyNotSent() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        verdict("a", SipMessageOutcomePolicy.Outcome.Refused("Blocked"))
        assertEquals(listOf("not sent a"), shown())
    }

    @Test
    fun aRefusalAfterTheNoticeCorrectsItAndTheOldNameChangeIsDropped() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        shown()
        val oldName = nameFound
        verdict("a", SipMessageOutcomePolicy.Outcome.Refused("Blocked"))
        shown()
        oldName()
        assertEquals(listOf("not confirmed a", "not sent a"), shown())
    }

    @Test
    fun aConversationOpenedAndLeftAgainBeforeTheNoticeIsDueGivesNone() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        notices.seen("thread")
        assertEquals(emptyList<String>(), shown().filterNot { it == "clear a" })
    }

    @Test
    fun openingTheConversationTakesItsNoticesAwayForGood() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        send("b", thread = "other")
        verdict("b", SipMessageOutcomePolicy.Outcome.Failed("404"))
        shown()
        events.clear()
        notices.seen("other")
        nameFound()
        assertEquals(listOf("clear b"), shown())
    }

    @Test
    fun aDeletedConversationOrTextGivesNone() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        notices.threadDeleted("thread")
        send("b")
        verdict("b", SipMessageOutcomePolicy.Outcome.Failed("404"))
        notices.deleted("b")
        assertEquals(listOf("clear a", "clear b"), shown())
    }

    @Test
    fun aTextStillUnderWayIsNotForgottenHoweverManyFollow() {
        send("a")
        repeat(1_500) {
            send("n$it")
            verdict("n$it", SipMessageOutcomePolicy.Outcome.Accepted)
        }
        verdict("a", SipMessageOutcomePolicy.Outcome.NotConfirmed)
        assertEquals(listOf("not confirmed a"), shown())
    }

    @Test
    fun aSimTextAndAReceivedTextGiveNone() {
        send("sim", VoipMessageTransport.CARRIER_SMS)
        write("sim", VoipMessageStatus.FAILED)
        send("in")
        rows["in"] = rows.getValue("in").copy(direction = VoipMessageDirection.INCOMING)
        write("in", VoipMessageStatus.FAILED)
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun nothingIsPostedWhileTheStoreHoldsItsLock() {
        send("a")
        verdict("a", SipMessageOutcomePolicy.Outcome.Failed("404"))
        assertTrue(events.isEmpty())
        assertEquals(1, waiting.size)
    }

    // The repository, the service and the app are Android classes without a JVM harness: source pins.

    private fun source(name: String) = listOf(
        File("src/main/java/org/evensteven/phone/$name"),
        File("app/src/main/java/org/evensteven/phone/$name"),
    ).first { it.exists() }.readText()

    @Test
    fun theRepositoryReportsEveryChangeButNotTheRestartSettlement() {
        val repository = source("messaging/VoipMessageRepository.kt")
        val apply = repository.substringAfter("private fun applyStatus(").substringBefore("private fun nextStatusUpdate(")
        assertTrue(
            apply.indexOf("unsentNotices?.changed(row, next.first)") > apply.indexOf("writeStatusLocked(messageId, next.first, detail)"),
        )
        val insert = repository.substringAfter("private fun insertOrReplace(").substringBefore("companion object")
        // A verdict that came before its row must find the text known as sent now.
        assertTrue(insert.indexOf("unsentNotices?.stored(msg)") in 0 until insert.indexOf("updateStatus(msg.id, held.first"))
        val restart = repository.substringAfter("private fun reconcileInterruptedSipSends(").substringBefore("\n    }\n")
        assertTrue(repository.contains("unsentNotices?.threadDeleted(threadKey)"))
        assertTrue(repository.contains("unsentNotices?.deleted(messageId)"))
        assertFalse(restart.contains("unsentNotices") || restart.contains("applyStatus("))
    }

    @Test
    fun eachTextHasItsOwnNoticeAndOpeningTheConversationTakesAllAway() {
        val service = source("service/SipForegroundService.kt")
        val show = service.substringAfter("fun showUnsentMessageNotification(").substringBefore("fun cancelUnsentMessageNotification(")
        assertTrue(show.contains("val id = messageId.hashCode()"))
        assertTrue(show.contains("nm.notify(identity.tag, id, builder.build())"))
        assertTrue(show.contains("putExtra(MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)"))
        assertTrue(show.contains("VISIBILITY_PRIVATE"))
        val opened = service.substringAfter("fun cancelIncomingMessageNotification(").substringBefore("fun showUnsentMessageNotification(")
        assertTrue(opened.contains("unsentNotices?.seen(threadKey)"))
        assertTrue(show.contains("guarded = ifCurrent"))
        assertTrue(opened.contains("nm.activeNotifications.filter { it.tag == identity.tag }"))
        val announce = source("service/UnifiedCallCoordinator.kt")
            .substringAfter("fun announceUnsentMessage(").substringBefore("private fun notificationBodyFor(")
        assertTrue("the words of the SIM notice", announce.contains("carrierSendProblem("))
    }
}
