package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Behaviour of a whole "(n/m)" send on a fake clock, engine and row store (#747). */
class CounterJoinSenderTest {

    private var now = 0L
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val sent = mutableListOf<Pair<String, String>>() // rowId to body
    private val reports = mutableListOf<Pair<String, CounterJoinProgress>>()
    private val unclaimed = mutableListOf<String>()
    private var persistProgress = true
    private var engine: (String) -> String? = { "id${sent.size}" }

    private fun sender(limits: PacerLimits = PacerLimits.defaultSender()) = CounterJoinSender(
        clockMs = { now },
        pacer = CounterJoinPacer({ now }, limits, limits),
        confirmTimeoutMs = 90_000,
        schedule = { delayMs, action -> timers += (now + delayMs) to action },
        sendPiece = { request, body ->
            sent += request.rowId to body
            engine(body)
        },
        report = { row, progress ->
            reports += row to progress
            progress !is CounterJoinProgress.InProgress || persistProgress
        },
        unclaimedStatus = { id, _, _ -> unclaimed += id },
    )

    private fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = timers.filter { it.first <= end }.minByOrNull { it.first } ?: break
            timers.remove(next)
            now = maxOf(now, next.first)
            next.second()
        }
        now = end
    }

    private fun request(row: String = "row", to: String = "bob") = CounterJoinRequest(row, "acc", to, to)
    private fun last(row: String = "row") = reports.last { it.first == row }.second
    private fun CounterJoinSender.ok(id: String) = assertTrue(onStatus(id, CjStatus.SENT, ""))

    @Test
    fun `a refused storage mark prevents the next engine handoff`() {
        val s = sender()
        persistProgress = false
        s.start(request(), listOf("a", "b"))
        assertTrue(sent.isEmpty())
        assertEquals(CounterJoinProgress.Failed(0, 2, CounterJoinSequencer.StopReason.StoreUnavailable, ""), last())
        persistProgress = true
        s.start(request("other"), listOf("a", "b", "c"))
        s.ok("id1")
        persistProgress = false
        advance(100_000)
        assertEquals(CounterJoinProgress.NotConfirmed(1, 3), last("other"))
        assertEquals(1, sent.size)
    }

    @Test
    fun `pieces go out in order, each after the answer and the spacing`() {
        val s = sender()
        s.start(request(), listOf("a (1/3)", "b (2/3)", "c (3/3)"))
        advance(60_000)
        assertEquals("no second piece before an answer", 1, sent.size)
        s.ok("id1")
        advance(4_999)
        assertEquals(1, sent.size)
        advance(1)
        assertEquals(2, sent.size)
        assertEquals(CounterJoinProgress.InProgress(1, 3), last())
        s.ok("id2")
        advance(5_000)
        assertEquals(CounterJoinProgress.InProgress(2, 3), last())
        s.ok("id3")
        assertEquals(CounterJoinProgress.Sent(3), last())
        assertEquals(listOf("a (1/3)", "b (2/3)", "c (3/3)"), sent.map { it.second })
        advance(1_000_000)
        assertEquals("nothing is resent", 3, sent.size)
        assertEquals(CounterJoinProgress.Sent(3), last())
    }

    @Test
    fun `answer that beats the return of the engine call is not lost`() {
        lateinit var s: CounterJoinSender
        engine = { "id${sent.size}".also { id -> s.onStatus(id, CjStatus.SENT, "") } }
        s = sender()
        s.start(request(), listOf("a (1/2)", "b (2/2)"))
        advance(5_000)
        assertEquals(CounterJoinProgress.Sent(2), last())
        assertTrue(unclaimed.isEmpty())
    }

    @Test
    fun `verdict of another message during a dispatch is handed back`() {
        lateinit var s: CounterJoinSender
        engine = { s.onStatus("other", CjStatus.FAILED, "x"); "id1" }
        s = sender()
        s.start(request(), listOf("a (1/2)", "b (2/2)"))
        assertEquals(listOf("other"), unclaimed)
        assertFalse(s.onStatus("other", CjStatus.SENT, ""))
    }

    @Test
    fun `engine refusal in the middle is a visible 1 of 3`() {
        engine = { if (sent.size == 2) null else "id${sent.size}" }
        val s = sender()
        s.start(request(), listOf("a (1/3)", "b (2/3)", "c (3/3)"))
        s.ok("id1")
        advance(1_000_000)
        assertEquals(CounterJoinProgress.Failed(1, 3, CounterJoinSequencer.StopReason.EngineRefused, ""), last())
        assertEquals(2, sent.size)
    }

    @Test
    fun `failed piece stops with its SIP reason`() {
        val s = sender()
        s.start(request(), listOf("a (1/2)", "b (2/2)"))
        s.onStatus("id1", CjStatus.FAILED, "503")
        advance(1_000_000)
        assertEquals(CounterJoinProgress.Failed(0, 2, CounterJoinSequencer.StopReason.PieceFailed, "503"), last())
        assertEquals(1, sent.size)
    }

    @Test
    fun `unanswered pieces stop the text as not confirmed`() {
        val s = sender()
        s.start(request("r1", "bob"), listOf("a (1/2)", "b (2/2)"))
        advance(90_000)
        assertEquals(CounterJoinProgress.NotConfirmed(0, 2), last("r1"))

        s.start(request("r2", "eve"), listOf("a (1/2)", "b (2/2)"))
        s.ok("id2")
        advance(5_000 + 90_000)
        assertEquals(CounterJoinProgress.NotConfirmed(1, 2), last("r2"))
        s.ok("id3")
        assertEquals("late verdict still counts", CounterJoinProgress.Sent(2), last("r2"))
        assertEquals(3, sent.size)
    }

    @Test
    fun `a provider refusal of the last piece after timeout keeps its words`() {
        val s = sender()
        s.start(request(), listOf("a (1/2)", "b (2/2)"))
        s.ok("id1")
        advance(95_000)
        assertEquals(CounterJoinProgress.NotConfirmed(1, 2), last())
        s.onStatus("id2", CjStatus.REJECTED, "SIP 403 Provider refused")
        assertEquals(CounterJoinProgress.Failed(1, 2, CounterJoinSequencer.StopReason.PieceRejected, "SIP 403 Provider refused"), last())
        assertEquals(2, sent.size)
    }

    @Test
    fun `timeout callback for second of three pieces stops without sending the third`() {
        val s = sender()
        s.start(request(), listOf("a (1/3)", "b (2/3)", "c (3/3)"))
        s.ok("id1")
        advance(5_000)
        assertTrue(s.onStatus("id2", CjStatus.UNKNOWN, ""))
        advance(100_000)
        s.ok("id2")
        assertEquals(CounterJoinProgress.NotConfirmed(1, 3), last())
        assertEquals(2, sent.size)
    }

    @Test
    fun `two texts to one recipient never interleave, another recipient does not wait`() {
        val s = sender()
        s.start(request("r1"), listOf("a (1/2)", "b (2/2)"))
        s.start(request("r2"), listOf("c (1/2)", "d (2/2)"))
        s.start(request("r3", "eve"), listOf("e (1/2)", "f (2/2)"))
        assertEquals(listOf("r1", "r3"), sent.map { it.first })
        s.ok("id1")
        advance(5_000)
        s.ok("id3")
        advance(5_000)
        s.ok("id4")
        advance(5_000)
        s.ok("id5")
        assertEquals(listOf("a (1/2)", "b (2/2)", "c (1/2)", "d (2/2)"), sent.filter { it.first != "r3" }.map { it.second })
        assertEquals(CounterJoinProgress.Sent(2), last("r2"))
    }

    @Test
    fun `engine exception is an unknown piece and does not block the next text`() {
        engine = { if (sent.size == 1) error("native") else "id${sent.size}" }
        val s = sender()
        s.start(request("r1"), listOf("a (1/2)", "b (2/2)"))
        assertEquals(
            CounterJoinProgress.NotConfirmed(0, 2),
            last("r1"),
        )
        s.start(request("r2"), listOf("c (1/2)", "d (2/2)"))
        assertEquals("r2" to "c (1/2)", sent.last())
        s.ok("id2")
        engine = { error("native") }
        advance(1_000_000)
        assertEquals("the last piece may have left", CounterJoinProgress.NotConfirmed(1, 2), last("r2"))
        assertEquals("nothing is resent", 3, sent.size)
    }

    @Test
    fun `two verdicts at once for the last piece end the text once`() {
        // Spinning, not a barrier: the threads must meet within nanoseconds.
        repeat(5_000) { round ->
            sent.clear(); reports.clear(); timers.clear()
            now += 600_000
            engine = { "id$round-${sent.size}" }
            val s = sender(PacerLimits(99, 99, 99, 99))
            s.start(request("r1"), listOf("a (1/1)"))
            s.start(request("r2"), listOf("b (1/1)"))
            val ready = java.util.concurrent.atomic.AtomicInteger()
            val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
            List(2) {
                kotlin.concurrent.thread {
                    ready.incrementAndGet()
                    while (ready.get() < 2) Thread.onSpinWait()
                    runCatching { s.onStatus("id$round-1", CjStatus.SENT, "") }.onFailure { errors += it }
                }
            }.forEach { it.join() }
            assertEquals(emptyList<Throwable>(), errors)
            advance(10_000)
            assertEquals("the next text starts once", listOf("r1", "r2"), sent.map { it.first })
        }
    }

    @Test
    fun `the engine and the row are never called with the lock held`() {
        lateinit var s: CounterJoinSender
        var probed = 0
        // Another thread must get through onStatus while the engine call runs.
        fun probe() {
            val t = kotlin.concurrent.thread { s.onStatus("other", CjStatus.SENDING, "") }
            t.join(5_000)
            assertFalse("lock held", t.isAlive)
            probed++
        }
        engine = { probe(); "id${sent.size}" }
        s = CounterJoinSender(
            { now }, CounterJoinPacer({ now }), 90_000,
            { delayMs, action -> timers += (now + delayMs) to action },
            { request, body -> sent += request.rowId to body; engine(body) },
            { row, progress -> probe(); reports += row to progress; true },
            { _, _, _ -> },
        )
        s.start(request(), listOf("a (1/2)", "b (2/2)"))
        s.ok("id1")
        advance(5_000)
        s.ok("id2")
        assertEquals(CounterJoinProgress.Sent(2), last())
        assertEquals("2 sends, 4 reports", 6, probed)
    }

    @Test
    fun `a stopped text does not block the next one`() {
        val s = sender()
        s.start(request("r1"), listOf("a (1/2)", "b (2/2)"))
        s.start(request("r2"), listOf("c (1/2)", "d (2/2)"))
        s.onStatus("id1", CjStatus.FAILED, "")
        advance(5_000)
        assertEquals("r2" to "c (1/2)", sent.last())
    }

    @Test
    fun `default budget lets the longest text through and refusal is visible`() {
        engine = { "id${sent.size}" }
        val s = sender()
        s.start(request(), (1..20).map { "p ($it/20)" })
        for (i in 1..20) { s.ok("id$i"); advance(5_000) }
        assertEquals(CounterJoinProgress.Sent(20), last())

        val small = sender(PacerLimits(1, 40, 120, 1000))
        now = 600_000
        small.start(request("r2"), listOf("a (1/2)", "b (2/2)"))
        small.ok("id21")
        advance(5_000)
        assertEquals(CounterJoinProgress.Failed(1, 2, CounterJoinSequencer.StopReason.PacerRefused, ""), last("r2"))
    }

    @Test
    fun `offer only when it saves pieces of a sendable text`() {
        assertTrue(Analysis(1, 3, "x").savesPieces)
        assertFalse(Analysis(1, 1, "x").savesPieces)
        assertFalse("original over the cap", Analysis(9, 0, "x").savesPieces)
        assertFalse(Analysis(null, 3, "x").savesPieces)
    }
}
