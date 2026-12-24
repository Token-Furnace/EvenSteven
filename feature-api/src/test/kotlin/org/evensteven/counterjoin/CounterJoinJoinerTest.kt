package org.evensteven.counterjoin

import org.evensteven.counterjoin.Counter
import org.evensteven.counterjoin.CounterSplit
import org.evensteven.counterjoin.JoinItem
import org.evensteven.counterjoin.JoinRow
import org.evensteven.counterjoin.counterOf
import org.evensteven.counterjoin.counterSuffix
import org.evensteven.counterjoin.joinPresentation
import org.evensteven.counterjoin.splitCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class CounterJoinJoinerTest {

    private fun row(
        id: String,
        body: String,
        ts: Long,
        sender: String = "s1",
        line: String = "l1",
        incoming: Boolean = true,
    ): JoinRow = JoinRow(id, sender, line, body, ts, incoming)

    private fun joinedIds(items: List<JoinItem>): List<List<String>> =
        items.filterIsInstance<JoinItem.Joined>().map { it.set.pieceRowIds }

    private fun joinedTexts(items: List<JoinItem>): List<String> =
        items.filterIsInstance<JoinItem.Joined>().map { it.set.text }

    /** Every row stays its own bubble, in arrival order: nothing joined, nothing dropped. */
    private fun assertAllSeparate(rows: List<JoinRow>) =
        assertEquals(rows.map { JoinItem.Message(it.id) }, joinPresentation(rows))

    private fun assertOneJoined(rows: List<JoinRow>, ids: List<String>, text: String) {
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertEquals(listOf(ids), joinedIds(items))
        assertEquals(listOf(text), joinedTexts(items))
    }

    // ---------- parser / split / suffix ----------

    @Test
    fun `valid counters`() {
        assertEquals(Counter(1, 2), counterOf("abc (1/2)"))
        assertEquals(Counter(1, 2), counterOf("abc(1/2)"))
        assertEquals(Counter(1, 2), counterOf("(1/2)"))
        assertEquals(Counter(1, 2), counterOf(" (1/2)"))
        assertEquals(Counter(20, 20), counterOf("x (20/20)"))
        assertEquals(Counter(1, 20), counterOf("x (1/20)"))
        assertEquals(Counter(1, 2), counterOf("x (01/02)")) // leading zeros numeric
        assertEquals(Counter(2, 2), counterOf("x (02/02)"))
    }

    @Test
    fun `invalid counters are not candidates`() {
        assertNull(counterOf("abc (1/1)"))       // m == 1
        assertNull(counterOf("abc (0/2)"))       // n == 0
        assertNull(counterOf("abc (00/2)"))      // n == 0 with zeros
        assertNull(counterOf("abc (2/1)"))       // n > m
        assertNull(counterOf("abc (21/21)"))     // n/m > 20
        assertNull(counterOf("abc (1/21)"))      // m > 20
        assertNull(counterOf("abc (1/100)"))     // 3-digit group
        assertNull(counterOf("abc (1/2) trailing"))
        assertNull(counterOf("abc (1/2) "))
        assertNull(counterOf("abc (1/2)\n"))     // strict end, no trimming
        assertNull(counterOf("abc (1/2)\r\n"))
        assertNull(splitCounter("abc (1/2)\n"))
        assertNull(counterSuffix("abc (1/2)\r\n"))
        assertNull(counterOf("abc \u0661/\u0662")) // non-ASCII digits
        assertNull(counterOf(""))
        assertNull(counterOf("no counter"))
    }

    @Test
    fun `suffix and payload remove exactly one space plus counter`() {
        assertEquals(" (1/2)", counterSuffix("abc (1/2)"))
        assertEquals("(1/2)", counterSuffix("abc(1/2)"))
        assertEquals(" (01/02)", counterSuffix("abc (01/02)"))

        assertEquals(CounterSplit(Counter(1, 2), "abc"), splitCounter("abc (1/2)"))
        assertEquals(CounterSplit(Counter(1, 2), "abc"), splitCounter("abc(1/2)"))
        // two spaces before the counter: the regex consumes one, the other is payload
        assertEquals(CounterSplit(Counter(1, 2), "a "), splitCounter("a  (1/2)"))
        // tab before the counter is payload, not the separator
        assertEquals(CounterSplit(Counter(1, 2), "a\t"), splitCounter("a\t(1/2)"))
        // empty payload allowed
        assertEquals(CounterSplit(Counter(1, 2), ""), splitCounter("(1/2)"))
        assertEquals(CounterSplit(Counter(1, 2), ""), splitCounter(" (1/2)"))
        // payload keeps leading whitespace of the original text
        assertEquals(CounterSplit(Counter(1, 2), "  lead"), splitCounter("  lead (1/2)"))
        // whitespace before the counter is payload, not trimmed
        assertEquals(CounterSplit(Counter(1, 2), "trail  "), splitCounter("trail   (1/2)"))
        // CRLF / LF / tabs inside the payload survive
        val body = "a\r\nb\tc  \n (2/3)"
        val split = checkNotNull(splitCounter(body))
        assertEquals("a\r\nb\tc  \n", split.payload)
        assertEquals(" (2/3)", split.counter.let { " (${it.n}/${it.m})" })
    }

    // ---------- joiner: basics ----------

    @Test
    fun `in-order two pieces join`() {
        val rows = listOf(
            row("1", "hello (1/2)", 1000),
            row("2", "world (2/2)", 2000),
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertTrue(items[0] is JoinItem.Joined)
        val j = items[0] as JoinItem.Joined
        assertEquals(listOf("1", "2"), j.set.pieceRowIds)
        assertEquals("helloworld", j.set.text)
        assertEquals(1000L, j.set.timestampMs)
    }

    @Test
    fun `piece 2 before piece 1 joins`() = assertOneJoined(
        listOf(
            row("2", "world (2/2)", 1000),
            row("1", "hello (1/2)", 2000),
        ),
        listOf("1", "2"), "helloworld",
    )

    @Test
    fun `piece 3 before piece 2 joins`() = assertOneJoined(
        listOf(
            row("1", "a (1/3)", 0),
            row("3", "c (3/3)", 119_000),
            row("2", "b (2/3)", 119_500),
        ),
        listOf("1", "2", "3"), "abc",
    )

    @Test
    fun `the next text takes its piece 1 back from a leftover piece`() {
        // Review of PR #927: A1 is lost, then text B follows within the window.
        // Without a message id [A2, B1] looks like one text that arrived in the
        // wrong order. B2 settles it.
        val rows = listOf(
            row("A2", "end of A (2/2)", 0),
            row("B1", "start of B (1/2)", 5_000),
        )
        assertEquals(listOf(listOf("B1", "A2")), joinedIds(joinPresentation(rows)))
        val settled = joinPresentation(rows + row("B2", " end of B (2/2)", 10_000))
        assertEquals(listOf("A2"), settled.filterIsInstance<JoinItem.Message>().map { it.rowId })
        assertEquals(listOf("start of B end of B"), joinedTexts(settled))
    }

    @Test
    fun `text after a lost piece 1 joins with its own pieces only`() {
        val items = joinPresentation(
            listOf(
                row("A2", "end of A (2/2)", 0),
                row("B1", "start of B, (1/2)", 5_000),
                row("B2", "end of B (2/2)", 10_000),
            )
        )
        assertEquals(JoinItem.Message("A2"), items[0])
        assertEquals(listOf(listOf("B1", "B2")), joinedIds(items))
        assertEquals(listOf("start of B,end of B"), joinedTexts(items))
        assertEquals(2, items.size)
    }

    @Test
    fun `leftover after a duplicate never joins the next text`() {
        // Review of PR #927: A2 arrives twice, which closes A; A3 is a leftover.
        val items = joinPresentation(
            listOf(
                row("A1", "a1 (1/3)", 0),
                row("A2", "a2 (2/3)", 5_000),
                row("A2dup", "a2 (2/3)", 6_000),
                row("A3", "a3 (3/3)", 10_000),
                row("B1", "b1 (1/3)", 15_000),
                row("B2", "b2 (2/3)", 20_000),
                row("B3", "b3 (3/3)", 25_000),
            )
        )
        assertEquals(listOf("A1", "A2", "A2dup", "A3").map { JoinItem.Message(it) }, items.take(4))
        assertEquals(listOf(listOf("B1", "B2", "B3")), joinedIds(items))
        assertEquals(5, items.size)
    }

    @Test
    fun `lost middle piece plus complete out of order next text never joins`() {
        // A loses A2; B is complete but arrives out of order (B2, B1, B3). The
        // first complete window [A1, A3, B2] is followed by B1: it starts with
        // piece 1 and another piece 1 follows, so the parse is ambiguous and
        // nothing may join (the old code joined it forever as "a1b2a3").
        assertAllSeparate(
            listOf(
                row("A1", "a1 (1/3)", 0),
                row("A3", "a3 (3/3)", 5_000),
                row("B2", "b2 (2/3)", 10_000),
                row("B1", "b1 (1/3)", 15_000),
                row("B3", "b3 (3/3)", 20_000),
            )
        )
    }

    @Test
    fun `chunk starting with piece 1 followed by another piece 1 stays separate`() {
        assertAllSeparate(
            listOf(
                row("A1", "a1 (1/3)", 0),
                row("B3", "b3 (3/3)", 5_000),
                row("B2", "b2 (2/3)", 10_000),
                row("B1", "b1 (1/3)", 15_000),
            )
        )
    }

    @Test
    fun `out of order text starting with piece 1 joins before an in order next text`() {
        // The in-order next text breaks the run, so the first text has no
        // following piece 1 competing with it and still joins.
        val items = joinPresentation(
            listOf(
                row("A1", "a1 (1/3)", 0),
                row("A3", "a3 (3/3)", 5_000),
                row("A2", "a2 (2/3)", 10_000),
                row("B1", "b1 (1/3)", 15_000),
                row("B2", "b2 (2/3)", 20_000),
                row("B3", "b3 (3/3)", 25_000),
            )
        )
        assertEquals(2, items.size)
        assertEquals(setOf("a1a2a3", "b1b2b3"), joinedTexts(items).toSet())
    }

    @Test
    fun `two out of order texts both starting with piece 1 stay separate`() {
        // Ambiguous overlapping windows: neither text may join, pieces stay
        // individual and openable instead of showing a fabricated text.
        assertAllSeparate(
            listOf(
                row("A1", "a1 (1/3)", 0),
                row("A3", "a3 (3/3)", 5_000),
                row("A2", "a2 (2/3)", 10_000),
                row("B1", "b1 (1/3)", 15_000),
                row("B3", "b3 (3/3)", 20_000),
                row("B2", "b2 (2/3)", 25_000),
            )
        )
    }

    @Test
    fun `exactly 120s between arrivals is allowed`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("2", "b (2/2)", 120_000),
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertTrue(items[0] is JoinItem.Joined)
    }

    @Test
    fun `more than 120s between arrivals closes unjoined and starts over`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("2", "b (2/2)", 120_001),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
        assertEquals(listOf("1", "2"), items.map { (it as JoinItem.Message).rowId })
    }

    @Test
    fun `missing piece never joins and pieces stay untouched`() {
        val rows = listOf(
            row("1", "a (1/3)", 0),
            row("2", "b (2/3)", 100),
            row("4", "d (4/3)", 200), // n > m is not a candidate
        )
        val items = joinPresentation(rows)
        assertEquals(3, items.size)
        assertTrue(items.all { it is JoinItem.Message })
        // row "4" isn't a candidate, so it stays individual
        assertEquals(listOf("1", "2", "4"), items.map { (it as JoinItem.Message).rowId })
    }

    @Test
    fun `missing piece with valid n leaves all individual`() {
        val rows = listOf(
            row("1", "a (1/3)", 0),
            row("3", "c (3/3)", 100),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `duplicate n closes open set unjoined and duplicate stays individual`() {
        val rows = listOf(
            row("1", "a (1/3)", 0),
            row("2", "b (2/3)", 100),
            row("2dup", "b2 (2/3)", 200),
            row("3", "c (3/3)", 300),
        )
        val items = joinPresentation(rows)
        assertEquals(4, items.size)
        assertTrue(items.all { it is JoinItem.Message })
        assertEquals(listOf("1", "2", "2dup", "3"), items.map { (it as JoinItem.Message).rowId })
    }

    @Test
    fun `piece 1 restarts a new set and closes the old one unjoined`() {
        val rows = listOf(
            row("1a", "a (1/3)", 0),
            row("2a", "b (2/3)", 100),
            row("1b", "c (1/3)", 200),
            row("2b", "d (2/3)", 300),
            row("3b", "e (3/3)", 400),
        )
        val items = joinPresentation(rows)
        assertEquals(3, items.size)
        assertEquals(listOf("1a", "2a"), items.take(2).map { (it as JoinItem.Message).rowId })
        val j = items[2] as JoinItem.Joined
        assertEquals(listOf("1b", "2b", "3b"), j.set.pieceRowIds)
        assertEquals("cde", j.set.text)
    }

    @Test
    fun `interleaved sets same m are separated at the next piece 1`() {
        // RULES: one open set per (sender,line,m).  B1 (piece 1) closes A and
        // starts B; A2 is then indistinguishable from B's piece 2, so it joins
        // with B1 and B2 is a duplicate n=2 that closes the set unjoined.
        // This is the literal RULES outcome; true parallel interleaving is not
        // supported by the one-open-set state machine.
        val rows = listOf(
            row("A1", "a (1/2)", 0),
            row("B1", "b (1/2)", 100),
            row("A2", "c (2/2)", 200),
            row("B2", "d (2/2)", 300),
        )
        val items = joinPresentation(rows)
        assertEquals(3, items.size)
        assertEquals("A1", (items[0] as JoinItem.Message).rowId)
        val j = items[1] as JoinItem.Joined
        assertEquals(listOf("B1", "A2"), j.set.pieceRowIds)
        assertEquals("bc", j.set.text)
        assertEquals("B2", (items[2] as JoinItem.Message).rowId)
    }

    @Test
    fun `interleaved sets where the second completes first`() {
        // A1,B1 close A and start B; B2 completes B; A2 then starts a new set
        // and never completes.  A1 stays individual (closed unjoined by B1).
        val rows = listOf(
            row("A1", "a (1/2)", 0),
            row("B1", "b (1/2)", 100),
            row("B2", "c (2/2)", 200),
            row("A2", "d (2/2)", 300),
        )
        val items = joinPresentation(rows)
        assertEquals(3, items.size)
        assertEquals("A1", (items[0] as JoinItem.Message).rowId)
        val j = items[1] as JoinItem.Joined
        assertEquals(listOf("B1", "B2"), j.set.pieceRowIds)
        assertEquals("bc", j.set.text)
        assertEquals("A2", (items[2] as JoinItem.Message).rowId)
    }

    @Test
    fun `sequential sets same key both join`() {
        val rows = listOf(
            row("1a", "a (1/2)", 0),
            row("2a", "b (2/2)", 100),
            row("1b", "c (1/2)", 200),
            row("2b", "d (2/2)", 300),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertEquals(listOf(listOf("1a", "2a"), listOf("1b", "2b")), joinedIds(items))
        assertEquals(listOf("ab", "cd"), joinedTexts(items))
    }

    @Test
    fun `different m never join across but each m joins`() {
        val rows = listOf(
            row("a1", "a (1/2)", 0),
            row("b1", "b (1/3)", 100),
            row("a2", "c (2/2)", 200),
            row("b2", "d (2/3)", 300),
            row("b3", "e (3/3)", 400),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        val byText = joinedTexts(items).toSet()
        assertEquals(setOf("ac", "bde"), byText)
    }

    @Test
    fun `different sender or line never join`() {
        val rows = listOf(
            row("1", "a (1/2)", 0, sender = "s1", line = "l1"),
            row("2", "b (2/2)", 100, sender = "s2", line = "l1"),
            row("3", "c (1/2)", 200, sender = "s1", line = "l2"),
            row("4", "d (2/2)", 300, sender = "s2", line = "l2"),
        )
        val items = joinPresentation(rows)
        assertEquals(4, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `same sender different line never join`() {
        val rows = listOf(
            row("1", "a (1/2)", 0, sender = "s1", line = "l1"),
            row("2", "b (2/2)", 100, sender = "s1", line = "l2"),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `non-incoming rows never participate`() {
        val rows = listOf(
            row("out1", "x (1/2)", 0, incoming = false),
            row("1", "a (1/2)", 100),
            row("2", "b (2/2)", 200),
        )
        val items = joinPresentation(rows)
        // The outgoing piece 1 must not seed or close anything: the incoming
        // 1,2 join and the outgoing row stays an individual bubble.
        assertEquals(2, items.size)
        assertEquals("out1", (items[0] as JoinItem.Message).rowId)
        val j = items[1] as JoinItem.Joined
        assertEquals(listOf("1", "2"), j.set.pieceRowIds)
        assertEquals("ab", j.set.text)
    }

    @Test
    fun `outgoing row between incoming pieces does not reset window`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("out", "x (1/2)", 50_000, incoming = false),
            row("2", "b (2/2)", 60_000),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals(listOf("1", "2"), j.set.pieceRowIds)
        assertEquals("ab", j.set.text)
        assertEquals("out", (items[1] as JoinItem.Message).rowId)
    }

    @Test
    fun `outgoing row inside a gap over 120s does not keep the set open`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("out", "x (1/2)", 100_000, incoming = false),
            row("2", "b (2/2)", 130_000),
        )
        assertEquals(listOf("1", "out", "2"), joinPresentation(rows).map { (it as JoinItem.Message).rowId })
    }

    @Test
    fun `expired leftover piece does not swallow the same piece of a new text`() {
        val rows = listOf(
            row("old", "x (2/3)", 0),
            row("n2", "b (2/3)", 600_100),
            row("n1", "a (1/3)", 600_000), // new text; rows are sorted by timestamp
            row("n3", "c (3/3)", 600_200),
        )
        val items = joinPresentation(rows)
        assertEquals("old", (items[0] as JoinItem.Message).rowId)
        assertEquals("abc", (items[1] as JoinItem.Joined).set.text)
        assertEquals(2, items.size)
    }

    // ---------- hand-typed lookalikes / false positives ----------

    @Test
    fun `counter-like text inside the body that is not at the end is not a candidate`() {
        assertNull(counterOf("we met (2/5) at noon"))
        assertNull(counterOf("see (1/2) now"))
        val rows = listOf(
            row("1", "we met (2/5) at noon", 0),
            row("2", "then (2/5) later", 100),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `hand typed full set in order joins`() {
        val rows = listOf(
            row("1", "first part (1/2)", 0),
            row("2", "second part (2/2)", 100),
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertEquals("first partsecond part", (items[0] as JoinItem.Joined).set.text)
    }

    @Test
    fun `hand typed incomplete set does nothing`() {
        val rows = listOf(
            row("1", "first part (1/2)", 0),
            row("x", "unrelated (1/1)", 100), // m=1 not candidate
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `natural text ending in a non-counter is not joined`() {
        val rows = listOf(
            row("1", "hello world", 0),
            row("2", "second message", 100),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    // ---------- bit-perfect / addendum ----------

    @Test
    fun `payload whitespace is preserved and suffix removal is exact`() {
        val rows = listOf(
            row("1", "para one  (1/2)", 0),      // payload "para one " (one trailing space before counter)
            row("2", "two  (2/2)", 100),          // payload "two " (two spaces? body has two before ( -> one payload)
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        // body "para one  (1/2)": regex eats one space, payload "para one "
        // body "two  (2/2)": payload "two "
        assertEquals("para one two ", (items[0] as JoinItem.Joined).set.text)
    }

    @Test
    fun `crlf lf tabs and blank lines survive byte for byte`() {
        val original = "line1\r\n\r\n  indented  \n\ttab  \nlast  \n"
        val pieces = listOf(
            "line1\r\n\r\n  indented  \n",
            "\ttab  \nlast  \n",
        )
        val rows = pieces.mapIndexed { i, payload ->
            row((i + 1).toString(), payload + " (${i + 1}/${pieces.size})", i * 100L)
        }
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals(original, j.set.text)
        assertEquals(original, j.set.text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
    }

    @Test
    fun `emoji surrogate pair and combining marks survive`() {
        val original = "hi \uD83D\uDE00 family \u0065\u0301 end"
        val pieces = listOf(
            "hi \uD83D\uDE00 family ",
            "\u0065\u0301 end",
        )
        val rows = pieces.mapIndexed { i, payload ->
            row((i + 1).toString(), payload + " (${i + 1}/${pieces.size})", i * 100L)
        }
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertEquals(original, (items[0] as JoinItem.Joined).set.text)
    }

    @Test
    fun `piece 1 last joins`() = assertOneJoined(
        listOf(
            row("2", "two (2/3)", 1000),
            row("3", "three (3/3)", 2000),
            row("1", "one (1/3)", 3000),
        ),
        listOf("1", "2", "3"), "onetwothree",
    )

    @Test
    fun `rows list is not mutated and output follows timestamp order`() {
        val rows = mutableListOf(
            row("2", "b (2/2)", 2000),
            row("1", "a (1/2)", 1000),
        )
        val snapshot = rows.toList()
        val items = joinPresentation(rows)
        assertEquals(snapshot, rows)
        assertEquals(1, items.size)
        assertEquals("ab", (items[0] as JoinItem.Joined).set.text)
    }

    @Test
    fun `m20 cap works`() {
        val rows = (1..20).map { i ->
            row(i.toString(), "p$i ($i/20)", i * 1000L)
        }
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals(20, j.set.pieceRowIds.size)
        assertEquals((1..20).joinToString("") { "p$it" }, j.set.text)
    }

    @Test
    fun `late duplicate after completion starts a new set and does not merge`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("2", "b (2/2)", 100),
            row("2late", "b2 (2/2)", 200),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals(listOf("1", "2"), j.set.pieceRowIds)
        assertEquals("ab", j.set.text)
        assertEquals("2late", (items[1] as JoinItem.Message).rowId)
    }

    @Test
    fun `empty input and all non-candidates`() {
        assertEquals(emptyList<JoinItem>(), joinPresentation(emptyList()))
        val items = joinPresentation(listOf(row("1", "hello", 0), row("2", "world", 1)))
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `zero timestamp ties keep input order`() {
        // Equal timestamps: stable order decides. Piece 1 first in input -> joins.
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("2", "b (2/2)", 0),
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        assertEquals("ab", (items[0] as JoinItem.Joined).set.text)
    }

    @Test
    fun `counter with leading zeros joins and removes the exact suffix`() {
        val rows = listOf(
            row("1", "a (01/02)", 0),
            row("2", "b (02/02)", 100),
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals(listOf("1", "2"), j.set.pieceRowIds)
        assertEquals("ab", j.set.text)
    }

    @Test
    fun `n greater than m is not a candidate and never closes a set`() {
        val rows = listOf(
            row("1", "a (1/2)", 0),
            row("2", "b (3/2)", 100), // n=3 > m=2 -> not a candidate, stays individual
            row("1dup", "c (1/2)", 200),
            row("2b", "d (2/2)", 300),
        )
        val items = joinPresentation(rows)
        // "3/2" ignored; the set 1, 1dup? 1dup n=1 closes the open set unjoined,
        // then 2b completes a new set with 1dup/2b.
        assertEquals(3, items.size)
        assertEquals("1", (items[0] as JoinItem.Message).rowId)
        assertEquals("2", (items[1] as JoinItem.Message).rowId)
        val j = items[2] as JoinItem.Joined
        assertEquals(listOf("1dup", "2b"), j.set.pieceRowIds)
        assertEquals("cd", j.set.text)
    }

    @Test
    fun `window is between consecutive arrivals not from piece 1`() {
        val rows = listOf(
            row("1", "a (1/3)", 0),
            row("2", "b (2/3)", 100_000),
            row("3", "c (3/3)", 220_000), // exactly 120000 after piece 2
        )
        val items = joinPresentation(rows)
        assertEquals(1, items.size)
        val j = items[0] as JoinItem.Joined
        assertEquals("abc", j.set.text)
        assertEquals(0L, j.set.timestampMs)
    }

    @Test
    fun `window over 120s between consecutive arrivals closes even if piece 1 is older`() {
        val rows = listOf(
            row("1", "a (1/3)", 0),
            row("2", "b (2/3)", 100_000),
            row("3", "c (3/3)", 220_001), // 120001 after piece 2
        )
        val items = joinPresentation(rows)
        assertEquals(3, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `leading zero on m is still numeric and in bounds`() {
        assertEquals(Counter(1, 2), counterOf("x (1/02)"))
        assertEquals(Counter(20, 20), counterOf("x (20/20)"))
        assertNull(counterOf("x (00/02)"))
        assertNull(counterOf("x (21/20)"))
    }

    @Test
    fun `arrival 2 1 3 joins`() = assertOneJoined(
        listOf(
            row("2", "b (2/3)", 0),
            row("1", "a (1/3)", 100),
            row("3", "c (3/3)", 200),
        ),
        listOf("1", "2", "3"), "abc",
    )

    @Test
    fun `a competing piece keeps an out of order set apart`() {
        val shuffled = listOf(
            row("1", "a (1/3)", 1_000_000),
            row("3", "c (3/3)", 1_001_000),
            row("2", "b (2/3)", 1_002_000),
        )
        for (n in 2..3) {
            assertAllSeparate(shuffled + row("after", "x ($n/3)", 1_003_000))
            assertAllSeparate(listOf(row("before", "x ($n/3)", 999_000)) + shuffled)
            // Outside the window it is no competitor.
            assertEquals(1, joinedIds(joinPresentation(shuffled + row("after", "x ($n/3)", 1_122_001))).size)
            assertEquals(1, joinedIds(joinPresentation(listOf(row("before", "x ($n/3)", 879_999)) + shuffled)).size)
        }
        // Neither is another sender, line, m, or an ordinary text.
        val others = listOf(
            row("o1", "x (2/3)", 1_001_500, sender = "s2"),
            row("o2", "x (2/3)", 1_001_500, line = "l2"),
            row("o3", "x (2/4)", 1_001_500),
            row("o4", "just talking", 1_001_500),
            row("o5", "x (2/3)", 1_001_500, incoming = false),
        )
        assertEquals(listOf("abc"), joinedTexts(joinPresentation(shuffled + others)))
    }

    @Test
    fun `the start of the next text does not take an out of order set apart`() {
        val first = listOf(row("A2", "a2 (2/2)", 0), row("A1", "a1 (1/2)", 1_000))
        val next = listOf(row("B1", "b1 (1/2)", 6_000), row("B2", "b2 (2/2)", 11_000))
        assertEquals(listOf("a1a2"), joinedTexts(joinPresentation(first + next.take(1))))
        assertEquals(setOf("a1a2", "b1b2"), joinedTexts(joinPresentation(first + next)).toSet())
    }

    @Test
    fun `an out of order set joins right after a text that came in order`() {
        val rows = listOf(1 to "A", 2 to "A", 3 to "A", 1 to "B", 3 to "B", 2 to "B")
            .mapIndexed { i, (n, t) -> row("$t$n", "$t$n ($n/3)", i * 5_000L) }
        assertEquals(listOf("A1A2A3", "B1B2B3"), joinedTexts(joinPresentation(rows)))
    }

    @Test
    fun `leftovers on both sides of a joined text never join each other`() {
        val rows = listOf(
            row("A2", "a2 (2/2)", 0),
            row("B1", "b1 (1/2)", 5_000),
            row("B2", "b2 (2/2)", 10_000),
            row("C1", "c1 (1/2)", 15_000),
        )
        assertEquals(listOf("b1b2"), joinedTexts(joinPresentation(rows)))
    }

    @Test
    fun `one lost piece never leaves a mixed text behind and no row disappears`() {
        for (m in 2..6) for (lost in 0 until 3 * m) {
            val rows = (0 until 3 * m).filter { it != lost }.map { i ->
                val text = "ABC"[i / m]
                row("$text${i % m + 1}", "$text (${i % m + 1}/$m)", i * 5_000L)
            }
            val items = joinPresentation(rows)
            for (text in joinedTexts(items)) assertEquals("m=$m lost=$lost", 1, text.toSet().size)
            val shown = items.flatMap { if (it is JoinItem.Joined) it.set.pieceRowIds else listOf((it as JoinItem.Message).rowId) }
            assertEquals("m=$m lost=$lost", rows.map { it.id }.sorted(), shown.sorted())
            assertEquals("m=$m lost=$lost", 2, joinedIds(items).size)
        }
    }

    @Test
    fun `random arrivals never lose or repeat a row`() {
        val rng = Random(927)
        repeat(3_000) {
            val m = rng.nextInt(2, 5)
            var ts = 0L
            val rows = List(rng.nextInt(1, 14)) { i ->
                ts += if (rng.nextInt(8) == 0) 130_000L else 5_000L
                row("r$i", "p$i (${rng.nextInt(1, m + 1)}/$m)", ts)
            }
            val items = joinPresentation(rows)
            val shown = items.flatMap { if (it is JoinItem.Joined) it.set.pieceRowIds else listOf((it as JoinItem.Message).rowId) }
            assertEquals(rows.map { it.id }.sorted(), shown.sorted())
        }
    }

    @Test
    fun `duplicate piece 1 while open closes unjoined and reseeds at piece 1`() {
        // a1 (piece 1) opens set A; a2 is a duplicate piece 1 while A is open ->
        // close A unjoined and seed a new set B at piece 1; b1 completes B.
        val rows = listOf(
            row("a1", "one (1/2)", 1000),
            row("a2", "one-again (1/2)", 2000), // n == 1 while A open -> close A, seed B
            row("b1", "two (2/2)", 3000),       // B completes (a2 + b1)
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items[0] is JoinItem.Message)
        assertEquals("a1", (items[0] as JoinItem.Message).rowId)
        val j = items[1] as JoinItem.Joined
        assertEquals(listOf("a2", "b1"), j.set.pieceRowIds)
        assertEquals("one-againtwo", j.set.text)
        assertEquals(2000L, j.set.timestampMs)
    }

    // ---------- negative across sender / line ----------

    @Test
    fun `negative_across_sender_same_line_m_different_sender_no_join`() {
        // Same line "l", same m=2, different senders -> no join, pieces individual.
        val rows = listOf(
            row("s1", "a (1/2)", 1000, sender = "s1", line = "l"),
            row("s2", "b (2/2)", 2000, sender = "s2", line = "l"),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
        assertEquals(listOf("s1", "s2"), items.map { (it as JoinItem.Message).rowId })
    }

    @Test
    fun `negative_across_line_same_sender_m_different_line_no_join`() {
        // Same sender "s", same m=2, different lines -> no join, pieces individual.
        val rows = listOf(
            row("p1", "a (1/2)", 1000, sender = "s", line = "l1"),
            row("p2", "b (2/2)", 2000, sender = "s", line = "l2"),
        )
        val items = joinPresentation(rows)
        assertEquals(2, items.size)
        assertTrue(items.all { it is JoinItem.Message })
        assertEquals(listOf("p1", "p2"), items.map { (it as JoinItem.Message).rowId })
    }

    // ---------- false positives: lone natural / ordinary chat counters ----------

    @Test
    fun `loneNaturalMessageEnding34WithNoMatesNeverJoins`() {
        val items = joinPresentation(listOf(row("m", "hello (3/4)", 1000)))
        assertEquals(1, items.size)
        assertTrue(items[0] is JoinItem.Message)
        assertEquals("m", (items[0] as JoinItem.Message).rowId)
    }

    @Test
    fun `ordinary chat ending regex-like never joins unless set rules hold`() {
        // "see you later (3/4)" is a candidate but a lone message with no mate ->
        // stays individual; no set rules hold so nothing joins.
        val items = joinPresentation(listOf(row("m", "see you later (3/4)", 1000)))
        assertEquals(1, items.size)
        assertTrue(items[0] is JoinItem.Message)
        assertEquals("m", (items[0] as JoinItem.Message).rowId)
    }

    // ---------- true-end PIN ----------

    @Test
    fun `true_end_pin_counterOf_trailing_newline_not_candidate`() {
        // counter followed by a newline is NOT a candidate (strict end of body).
        assertNull(counterOf("x (2/5)\n"))
        assertNull(splitCounter("x (2/5)\n"))
        assertNull(counterSuffix("x (2/5)\n"))
    }

    @Test
    fun `true_end_pin_counterOf_newline_before_counter_payload_keeps_it`() {
        // newline BEFORE the counter is fine; the payload keeps the newline.
        assertEquals(Counter(2, 5), counterOf("x\n(2/5)"))
        val split = checkNotNull(splitCounter("x\n(2/5)"))
        assertEquals(Counter(2, 5), split.counter)
        assertEquals("x\n", split.payload)
        assertEquals("(2/5)", counterSuffix("x\n(2/5)"))
    }

    // ---------- copy-from-bubble same-bytes corpus (9 cases) ----------

    @Test
    fun `copy_from_bubble_same_bytes_corpus_cases`() {
        val corpus = listOf(
            "line one\n\nline two",                                  // blank lines
            "double  spaces here",                                    // double spaces
            "with\ttab\there",                                        // tabs
            "trailing  \n",                                           // trailing spaces + trailing newline
            "    indented block",                                     // indentation
            "\nleading newline",                                      // leading newline
            "crlf\r\nline",                                           // CRLF input
            "ZWJ emoji \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC66\u200D\uD83D\uDC66 end", // ZWJ sequence
            String(CharArray(3000) { 'x' })                           // 3000-character paste
        )
        for ((i, original) in corpus.withIndex()) {
            val half = original.length / 2
            val p1 = original.substring(0, half)
            val p2 = original.substring(half)
            val rows = listOf(
                row("c${i}a", "$p1 (1/2)", 1000L + i),
                row("c${i}b", "$p2 (2/2)", 2000L + i)
            )
            val items = joinPresentation(rows)
            assertEquals("corpus $i: exactly one joined item", 1, items.size)
            val joined = (items[0] as JoinItem.Joined).set
            assertEquals("corpus $i: pieceRowIds in n order", listOf("c${i}a", "c${i}b"), joined.pieceRowIds)
            // joined text byte-identical to the original (no transformation anywhere)
            assertEquals("corpus $i: byte-identical joined text = original", original, joined.text)
            assertEquals("corpus $i: timestamp of piece 1", 1000L + i, joined.timestampMs)
        }
    }

    // ==================================================================
    // Property tests merged from impl-tests-CounterJoinPropertyTest.kt
    // ==================================================================

    @Test
    fun `every arrival order joins`() {
        val rng = Random(747)
        for (m in 2..20) {
            for (trial in 0 until 30) {
                val payloads = payloadsFor(m, rng)
                val order = if (trial == 0) (1..m).toList() else shuffled(m, rng)
                val bodies = bodies(payloads)
                val rows = order.mapIndexed { idx, n ->
                    row("p$n", bodies[n - 1], idx.toLong() * 1000L)
                }
                val items = joinPresentation(rows)
                assertEquals("m=$m trial=$trial order=$order", 1, items.size)
                val j = items[0] as JoinItem.Joined
                assertEquals("m=$m trial=$trial", (1..m).map { "p$it" }, j.set.pieceRowIds)
                assertEquals("m=$m trial=$trial", payloads.joinToString(""), j.set.text)
                assertEquals("m=$m trial=$trial", order.indexOf(1).toLong() * 1000L, j.set.timestampMs)
            }
        }
    }

    @Test
    fun `any missing piece means no join at all`() {
        val rng = Random(99)
        for (m in 2..20) {
            for (trial in 0 until 40) {
                val payloads = payloadsFor(m, rng)
                val missing = rng.nextInt(1, m + 1)
                val present = (1..m).filter { it != missing }
                val order = present.shuffled(rng)
                val bodies = bodies(payloads)
                val rows = order.mapIndexed { idx, n ->
                    row("p$n", bodies[n - 1], idx.toLong() * 1000L)
                }
                val items = joinPresentation(rows)
                assertEquals("m=$m missing=$missing order=$order", present.size, items.size)
                assertTrue("m=$m missing=$missing", items.all { it is JoinItem.Message })
            }
        }
    }

    @Test
    fun `timeout in the middle prevents the join`() {
        val payloads = listOf("a", "b", "c", "d")
        val rows = listOf(
            row("1", bodies(payloads)[0], 0),
            row("2", bodies(payloads)[1], 1000),
            row("3", bodies(payloads)[2], 200_000), // >120s after 2
            row("4", bodies(payloads)[3], 201_000),
        )
        val items = joinPresentation(rows)
        assertEquals(4, items.size)
        assertTrue(items.all { it is JoinItem.Message })
    }

    @Test
    fun `long corpus round trip with whitespace-heavy splitter`() {
        val rng = Random(4242)
        repeat(300) {
            val len = rng.nextInt(1, 500)
            val text = buildString {
                var i = 0
                while (i < len) {
                    val token = listOf(
                        "a", "word", "  ", " ", "\t", "\n", "\r\n", "\n\n", "  \n",
                        "indented  ", "e\u0301", "\uD83D\uDE00", "z\u200D\uD83D\uDEF0",
                        "https://example.com/a b?c=d", "x", "  trailing  ",
                    )[rng.nextInt(16)]
                    append(token)
                    i += token.length
                }
                // random leading/trailing whitespace
                if (rng.nextInt(3) == 0) insert(0, "  \n")
                if (rng.nextInt(3) == 0) append("\t  \n")
            }
            if (text.isEmpty()) return@repeat
            val pieces = splitLikeApp(text, 40)
            if (pieces.size < 2 || pieces.size > 20) return@repeat
            val bodies = pieces.mapIndexed { i, p -> p + " (${i + 1}/${pieces.size})" }
            val rows = bodies.mapIndexed { i, b -> row("p${i + 1}", b, i.toLong() * 1000L) }
            val items = joinPresentation(rows)
            assertEquals("text=<${text.takeCompare()}> pieces=${pieces.size}", 1, items.size)
            val j = items[0] as JoinItem.Joined
            assertEquals("round trip failed for text=<${text.takeCompare()}>", text, j.set.text)
            // no piece payload after the first starts with whitespace (splitter rule)
            for (i in 1 until pieces.size) {
                assertTrue(
                    "piece ${i + 1} starts with whitespace: <${pieces[i].take(20)}>",
                    !pieces[i].isEmpty() && !pieces[i][0].isWhitespace()
                )
            }
        }
    }

    private fun String.takeCompare(): String =
        replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")

    private fun payloadsFor(m: Int, rng: Random): List<String> {
        val tokens = listOf(
            "w", "word", "x", "a b", "  two  ", "\t tab\t", "line\n",
            "\r\n", "  \n", "emoji\uD83D\uDE00", "e\u0301", "z\u200D\uD83D\uDEF0",
            "https://e.x/a b", "  ", "\n\n", "trailing ",
        )
        return List(m) {
            buildString {
                repeat(rng.nextInt(1, 5)) {
                    append(tokens[rng.nextInt(tokens.size)])
                }
            }
        }
    }

    private fun bodies(payloads: List<String>): List<String> =
        payloads.mapIndexed { i, p -> p + " (${i + 1}/${payloads.size})" }

    private fun shuffled(m: Int, rng: Random): List<Int> {
        val order = (1..m).toMutableList()
        for (i in order.indices) {
            val j = rng.nextInt(i, order.size)
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
        }
        return order
    }

    /** Cuts after whitespace runs within the last 20 units; never splits a surrogate pair or CRLF. */
    private fun splitLikeApp(text: String, maxUnits: Int): List<String> {
        val pieces = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + maxUnits, text.length)
            if (end < text.length) {
                var cut = -1
                var i = end - 1
                while (i > start && end - i <= 20) {
                    if (text[i].isWhitespace()) {
                        var j = i
                        while (j + 1 < end && text[j + 1].isWhitespace()) j++
                        cut = j + 1
                        break
                    }
                    i--
                }
                if (cut < 0) cut = end
                // a whitespace run starting exactly at the cut belongs to the
                // previous piece so the next piece never starts with whitespace
                if (cut < text.length && text[cut].isWhitespace()) {
                    var j = cut
                    while (j + 1 < text.length && text[j + 1].isWhitespace()) j++
                    cut = j + 1
                }
                // keep surrogate pairs and CRLF pairs intact
                while (cut > start && cut < text.length) {
                    val splitPair = Character.isHighSurrogate(text[cut - 1]) &&
                        Character.isLowSurrogate(text[cut])
                    val crlf = text[cut - 1] == '\r' && text[cut] == '\n'
                    if (splitPair) cut-- else if (crlf) cut++ else break
                }
                end = cut
            }
            pieces.add(text.substring(start, end))
            start = end
        }
        return pieces
    }

    // ------------------------------------------------------------------
    // Ordering contract (review #832 defect 3): the joiner must process rows in
    // stable ascending timestampMs order (ties keep input order). Deleting the
    // sort, or reversing tie order, must turn these red.
    // ------------------------------------------------------------------

    @Test
    fun orderingContractSortsAscendingByTimestamp() {
        val p1 = JoinRow("p1", "s", "l", "one (1/2)", 1000)
        val other = JoinRow("other", "s", "l", "plain text", 2000)
        val p2 = JoinRow("p2", "s", "l", "two (2/2)", 3000)
        // Newest first: without the sort piece 2 comes first and nothing joins.
        val items = joinPresentation(listOf(p2, other, p1))
        assertEquals(2, items.size)
        assertEquals(listOf("p1", "p2"), (items[0] as JoinItem.Joined).set.pieceRowIds)
        assertEquals(JoinItem.Message("other"), items[1])
    }

    @Test
    fun orderingContractTiesKeepInputOrder() {
        val m1 = JoinRow("m1", "s", "l", "hello", 5000)
        val m2 = JoinRow("m2", "s", "l", "world", 5000)
        val items = joinPresentation(listOf(m1, m2))
        assertEquals(listOf(JoinItem.Message("m1"), JoinItem.Message("m2")), items)
    }

}
