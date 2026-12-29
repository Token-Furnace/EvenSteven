package org.evensteven.phone.messaging

import org.evensteven.counterjoin.CjStatus
import org.evensteven.counterjoin.CounterJoinPacer
import org.evensteven.counterjoin.CounterJoinRequest
import org.evensteven.counterjoin.CounterJoinSender
import org.evensteven.phone.model.ProviderWords
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.ui.messages.ProviderDetailKind
import org.evensteven.phone.ui.messages.providerDetailKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Behavior regressions for offline SIP outcomes and provider words. */
class SplitReview1235Test {

    @Test
    fun providerWordsCollapseAsciiAndC1Controls() {
        assertEquals("before after", ProviderWords.bound("before\u0001after"))
        assertEquals("before after", ProviderWords.bound("before\u0085after"))
        val asciiAndC1 = ProviderWords.bound("a\u007fb\u009fc")
        assertEquals("a b c", asciiAndC1)
        assertFalse(asciiAndC1.any { it.code in 0x7f..0x9f })
    }

    private val accepted = mutableListOf<Pair<String, String>>() // accountId to body handed to the engine
    private val timers = ArrayDeque<() -> Unit>()
    private val rows = HashMap<String, Pair<VoipMessageStatus, String>>()
    private var offline = false
    private var now = 0L

    /** The real sender, row mapping and policy, wired as the coordinator and repository wire them. */
    private val sender = CounterJoinSender(
        clockMs = { now },
        pacer = CounterJoinPacer({ now }),
        confirmTimeoutMs = 90_000,
        schedule = { _, action -> timers += action },
        sendPiece = { request, body ->
            accepted += request.accountId to body
            "id${accepted.size}"
        },
        report = { row, progress ->
            val (status, detail) = counterJoinRow(
                progress, "${progress.kSent} of ${progress.m} sent", { "slow down" }, { "engine refused" },
            )
            val current = rows[row]?.first ?: VoipMessageStatus.QUEUED
            SipMessageOutcomePolicy.decidePieces(current, status, detail)
                ?.let { rows[row] = it.status to it.errorDetail }
        },
        unclaimedStatus = { _, _, _ -> },
        offline = { offline },
    )

    private fun start(row: String, account: String = "a", pieces: Int = 3) =
        sender.start(CounterJoinRequest(row, account, "bob", "bob"), (1..pieces).map { "$row $it" })

    private fun engine(piece: Int, status: VoipMessageStatus, detail: String = "") {
        val verdict = SipMessageOutcomePolicy.engineVerdict(status, detail)
        assertTrue(sender.onStatus("id$piece", CjStatus.valueOf(verdict.name), detail))
    }

    /** Runs the spacing or deadline timer set last. */
    private fun tick() {
        now += 90_000
        timers.removeLast().invoke()
    }

    private val timeout = "SIP 408 Request Timeout"
    private val forbidden = "SIP 403 Forbidden by policy"

    @Test
    fun lostReplyToTheFirstPieceIsNotConfirmed() {
        for ((status, detail) in listOf(VoipMessageStatus.REJECTED to timeout, VoipMessageStatus.FAILED to "")) {
            val row = "r$detail"
            start(row, account = row)
            engine(accepted.size, status, detail)
            assertEquals(VoipMessageStatus.UNKNOWN to "0 of 3 sent", rows[row])
        }
    }

    @Test
    fun silenceUntilTheDeadlineIsNotConfirmed() {
        start("r")
        tick()
        assertEquals(VoipMessageStatus.UNKNOWN to "0 of 3 sent", rows["r"])
    }

    @Test
    fun lostReplyToTheLastPieceIsNotConfirmedAndALateAcceptanceWins() {
        start("r", pieces = 2)
        engine(1, VoipMessageStatus.SENT)
        tick()
        engine(2, VoipMessageStatus.REJECTED, timeout)
        assertEquals(VoipMessageStatus.UNKNOWN to "1 of 2 sent", rows["r"])
        engine(2, VoipMessageStatus.SENT)
        assertEquals(VoipMessageStatus.SENT to "", rows["r"])
    }

    @Test
    fun realRefusalOfTheFirstPieceKeepsItsWords() {
        start("r")
        engine(1, VoipMessageStatus.REJECTED, forbidden)
        assertEquals(VoipMessageStatus.REJECTED to "0 of 3 sent — $forbidden", rows["r"])
    }

    @Test
    fun realRefusalOfAMiddlePieceKeepsItsWordsAndTheCount() {
        start("r")
        engine(1, VoipMessageStatus.SENT)
        tick()
        engine(2, VoipMessageStatus.REJECTED, forbidden)
        assertEquals(VoipMessageStatus.REJECTED to "1 of 3 sent — $forbidden", rows["r"])
        assertEquals(2, accepted.size)
    }

    @Test
    fun aLateRefusalOfAnUnansweredMiddlePieceReachesTheRow() {
        start("r")
        engine(1, VoipMessageStatus.SENT)
        tick()
        tick()
        assertEquals(VoipMessageStatus.UNKNOWN to "1 of 3 sent", rows["r"])
        engine(2, VoipMessageStatus.REJECTED, forbidden)
        assertEquals(VoipMessageStatus.REJECTED to "1 of 3 sent — $forbidden", rows["r"])
    }

    @Test
    fun offlineBeforeDispatchNeverCallsTheEngineAndALaterTryGoesOut() {
        offline = true
        start("r", pieces = 2)
        assertTrue(accepted.isEmpty())
        assertEquals(VoipMessageStatus.FAILED to ProviderSendAttempts.OFFLINE, rows["r"])
        offline = false
        start("again", pieces = 2)
        engine(1, VoipMessageStatus.SENT)
        tick()
        engine(2, VoipMessageStatus.SENT)
        assertEquals(VoipMessageStatus.SENT to "", rows["again"])
        assertEquals("the first try left nothing queued", listOf("again 1", "again 2"), accepted.map { it.second })
    }

    @Test
    fun offlineBeforeALaterPieceKeepsTheCountAndDoesNotHandItOver() {
        start("r")
        engine(1, VoipMessageStatus.SENT)
        offline = true
        tick()
        assertEquals(VoipMessageStatus.FAILED to "1 of 3 sent", rows["r"])
        assertEquals(1, accepted.size)
    }

    @Test
    fun aReconnectBetweenHandOffAndResultIsNotConfirmed() {
        start("r")
        offline = true // dropped again after the server may have taken the piece
        engine(1, VoipMessageStatus.FAILED)
        assertEquals(VoipMessageStatus.UNKNOWN to "0 of 3 sent", rows["r"])
    }

    @Test
    fun twoLinesKeepTheirOwnOutcomes() {
        start("x", account = "a")
        start("y", account = "b")
        engine(2, VoipMessageStatus.REJECTED, forbidden)
        engine(1, VoipMessageStatus.REJECTED, timeout)
        assertEquals(VoipMessageStatus.UNKNOWN to "0 of 3 sent", rows["x"])
        assertEquals(VoipMessageStatus.REJECTED to "0 of 3 sent — $forbidden", rows["y"])
    }

    @Test
    fun aDeathWhileAnyPieceIsInFlightIsNotConfirmed() {
        start("r")
        val id = SipMessageOutcomePolicy.PIECES_ROW_PREFIX + "r"
        fun restart() = rows.getValue("r").let { SipMessageOutcomePolicy.afterRestart(id, it.first, it.second)?.status }
        assertEquals(VoipMessageStatus.UNKNOWN, restart())
        engine(1, VoipMessageStatus.SENT)
        assertEquals("between pieces the rest certainly never left", VoipMessageStatus.FAILED, restart())
        tick()
        assertEquals(VoipMessageStatus.UNKNOWN, restart())
    }

    private fun single(detail: String) = SipMessageOutcomePolicy.decide(
        VoipMessageStatus.SENDING,
        when (SipMessageOutcomePolicy.engineVerdict(VoipMessageStatus.REJECTED, detail)) {
            VoipMessageStatus.REJECTED -> SipMessageOutcomePolicy.Outcome.Refused(detail)
            else -> SipMessageOutcomePolicy.Outcome.NotConfirmed
        },
    )

    @Test
    fun refusalsThatOnlyResembleTheLibraryPhrasesKeepTheirWords() {
        for (words in listOf("SIP 503 IO error on our trunk", "SIP 403 timeout", "SIP 403 IO error")) {
            assertEquals(VoipMessageStatus.REJECTED, single(words)?.status)
            assertEquals(words, single(words)?.errorDetail)
            start(words, account = words)
            engine(accepted.size, VoipMessageStatus.REJECTED, words)
            assertEquals(VoipMessageStatus.REJECTED to "0 of 3 sent — $words", rows[words])
        }
    }

    @Test
    fun theLibraryPhrasesAndAny408AreNoAnswer() {
        val hint = " (Enable Route via built-in Tailscale for this account)"
        val made = listOf("SIP 503 io error", "SIP 503 IO Error", "SIP 408 timeout", "SIP 408 Request Timeout", "SIP 503 io error$hint")
        for (detail in made) {
            assertEquals(detail, VoipMessageStatus.UNKNOWN, single(detail)?.status)
            start(detail, account = detail)
            engine(accepted.size, VoipMessageStatus.REJECTED, detail)
            assertEquals(VoipMessageStatus.UNKNOWN to "0 of 3 sent", rows[detail])
        }
    }

    /** The single-text path lives in the coordinator, which no unit test can build: order pin only. */
    @Test
    fun aSingleTextChecksForNoNetworkBeforeTheEngine() {
        val path = "org/evensteven/phone/service/UnifiedCallCoordinator.kt"
        val source = listOf(File("src/main/java/$path"), File("app/src/main/java/$path")).first { it.exists() }.readText()
        val send = source.substringAfter("fun sendSipMessage(").substringBefore("private val counterJoinWakeLock")
        val check = send.indexOf("isOfflineConfirmed()")
        assertTrue(check >= 0 && check < send.indexOf("eng.sendSipMessage("))
        assertTrue(send.substring(check).substringBefore("eng.sendSipMessage(").contains("return "))
    }

    @Test
    fun offlineErrorDetailKeepsExistingOfflinePresentationCategory() {
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(ProviderSendAttempts.OFFLINE_408))
        assertEquals(ProviderDetailKind.OFFLINE, providerDetailKind(ProviderSendAttempts.OFFLINE))
    }
}
