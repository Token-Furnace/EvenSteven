package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Arrays

/**
 * Unit tests for [CounterJoinSplitSeamAdapter] (counter-join split-seam adapter,
 * lane cellular #747, PACE slice open item 1).
 *
 * Pins the frozen adapter semantics only:
 *  - planPieces mirrors CounterJoinSplitter.split exactly (Ok -> Piece.body list,
 *    Refused -> reason = message).
 *  - analysis mirrors CounterJoinOffer.analyze: null when !changesEncoding,
 *    otherwise the FULL sequentially-replaced text with sendsAsNPieces /
 *    insteadOfMPieces mapped from piecesAfter / piecesBefore (negative -> null / 0).
 *
 * JUnit4 style (org.junit.Test / org.junit.Assert), pure Kotlin, deterministic,
 * fast, no network, zero Android imports. No coordinator/offer dialog coverage.
 */
class CounterJoinSplitSeamAdapterTest {

    private val adapter = CounterJoinSplitSeamAdapter()

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private fun assertUtf8Equals(expected: String, actual: String, what: String) {
        assertTrue(
            what + ": UTF-8 bytes differ (expected " + utf8(expected).size + " bytes, actual " +
                utf8(actual).size + " bytes)",
            Arrays.equals(utf8(expected), utf8(actual))
        )
    }

    private fun assertUtf8Equals(expected: String, actual: String?) {
        assertTrue("expected value must not be null", actual != null)
        assertUtf8Equals(expected, actual!!, "value")
    }

    /** Forward mirror loop exactly as CounterJoinOffer.analyze applies candidates. */
    private fun forwardMirror(text: String, candidates: List<Replacement>): String {
        var replaced = text
        for (c in candidates) {
            replaced = replaced.replace(c.from, c.to)
        }
        return replaced
    }

    private fun splitOkPieces(text: String): List<Piece> {
        val r = CounterJoinSplitter().split(text)
        assertTrue("expected Ok split for: " + text.take(40), r is SplitResult.Ok)
        return (r as SplitResult.Ok).pieces
    }

    private fun requireChangesEncoding(text: String): OfferAnalysis {
        val a = CounterJoinOffer.analyze(text)
        assertTrue("fixture must change encoding: " + text.take(40), a.changesEncoding)
        return a
    }

    // ------------------------------------------------------------------
    // fixtures
    // ------------------------------------------------------------------

    private val shortAscii = "Hello, world! This is a short ASCII text."
    private val multiAscii = "The quick brown fox jumps over the lazy dog. ".repeat(20)
    private val overCap = "\u0416".repeat(1300)

    private val plainAscii = "Hello plain ASCII 123"
    private val alreadyGsm = "plain \"quotes\" and - dashes ok"
    private val curlyEmojiStaysUcs2 = "\u2018emoji \uD83D\uDE00\u2019 tail"
    private val wsSpaces = "   "
    private val wsNbsp = "\u00A0\u00A0\u00A0"

    private val normalMix = "plain \u2018curly\u2019 mix \u2014 dash \u2026 dots \u00ABq\u00BB ok"
    private val normalMany = "\u201C".repeat(600)
    private val refusedAfter = "\u2026".repeat(1040)
    private val refusedBefore = "\u2018".repeat(1300)

    private val handA = "\u201CCurly \u2018single\u2019 \u201Dend\u201D \u2014 em \u2013 en \u2026 \u00ABguil\u00BB \u2039s\u203A"
    private val expectedA = "\"Curly 'single' \"end\" -- em - en ... <<guil>> <s>"
    private val handB = "It\u2019s \u201Cfine\u201D \u2013 en \u2013 dash \u2026 \u00BBtail\u00AB"
    private val expectedB = "It's \"fine\" - en - dash ... >>tail<<"

    private val tableMix = "\u201E low \u201A comma \u2010 hyph \u2011 \u2012 \u2212 minus \u2039x\u203A mix"
    private val allTable = "\u2018\u2019\u201C\u201D\u2013\u2014\u2010\u2011\u2012\u2212\u2026\u201A\u201E\u2039\u203A\u00AB\u00BB all seventeen"

    // ------------------------------------------------------------------
    // 1. planPieces Ok mapping
    // ------------------------------------------------------------------

    @Test
    fun planPiecesOkMapping_shortAsciiAndMultipiece() {
        for (text in listOf(shortAscii, multiAscii)) {
            val pieces = splitOkPieces(text)
            val plan = adapter.planPieces(text)
            assertTrue("expected Plan.Pieces for: " + text.take(40), plan is Plan.Pieces)
            val bodies = (plan as Plan.Pieces).bodies

            // adapter bodies == splitter Piece.body list, in order
            assertEquals(pieces.map { it.body }, bodies)
            assertEquals(pieces.size, bodies.size)

            // every body == payload + exactly one space + "(n/m)"
            val m = pieces.last().m
            for (i in pieces.indices) {
                val p = pieces[i]
                assertEquals(p.payload + " " + "(" + p.n + "/" + p.m + ")", p.body)
                assertTrue(bodies[i].endsWith(" " + "(" + p.n + "/" + p.m + ")"))
                // counters (i/m) i=1..m in order
                assertEquals(i + 1, p.n)
                assertEquals(m, p.m)
            }

            // strip exactly one space+counter suffix " (n/m)" per body, concatenate payloads
            val stripped = ArrayList<String>()
            for (i in bodies.indices) {
                val counter = "(" + (i + 1) + "/" + m + ")"
                val body = bodies[i]
                assertTrue("body must end with exactly one space+counter", body.endsWith(" " + counter))
                stripped.add(body.substring(0, body.length - 1 - counter.length))
            }
            val rejoined = stripped.joinToString("")
            assertUtf8Equals(text, rejoined, "payload concatenation")
            assertEquals(text, rejoined)

            if (text == multiAscii) {
                assertTrue("multi-piece text must yield >= 2 bodies", bodies.size >= 2)
                assertTrue("multi-piece m >= 2", m >= 2)
            }
        }
    }

    // ------------------------------------------------------------------
    // 2. planPieces Refused mapping + empty-text mirror
    // ------------------------------------------------------------------

    @Test
    fun planPiecesRefusedMapping_overCapAndEmpty() {
        val refused = CounterJoinSplitter().split(overCap)
        assertTrue("over-cap text must be refused by the splitter", refused is SplitResult.Refused)
        val expectedReason = (refused as SplitResult.Refused).message

        val plan = adapter.planPieces(overCap)
        assertTrue("over-cap must be Plan.Refused", plan is Plan.Refused)
        assertFalse("over-cap must not be Plan.Pieces", plan is Plan.Pieces)
        val reason = (plan as Plan.Refused).reason

        // reason EXACTLY byte-equal to CounterJoinSplitter().split(sameText).message, derived at runtime
        assertEquals(expectedReason, reason)
        assertUtf8Equals(expectedReason, reason, "refused reason")

        // plus one hardcoded assertion of the exact message string for the over-cap case
        assertEquals(
            "Text cannot be split into at most 20 SMS pieces while preserving content " +
                "and counter-join split rules (20-piece limit).",
            reason
        )
        assertUtf8Equals(
            "Text cannot be split into at most 20 SMS pieces while preserving content " +
                "and counter-join split rules (20-piece limit).",
            reason,
            "hardcoded refused reason"
        )

        // planPieces("") pinned equal to split("") mapping, whatever the splitter returns
        val emptyPlan = adapter.planPieces("")
        when (val emptyRef = CounterJoinSplitter().split("")) {
            is SplitResult.Ok -> {
                assertTrue("empty must mirror Ok", emptyPlan is Plan.Pieces)
                assertEquals(emptyRef.pieces.map { it.body }, (emptyPlan as Plan.Pieces).bodies)
            }
            is SplitResult.Refused -> {
                assertTrue("empty must mirror Refused", emptyPlan is Plan.Refused)
                assertEquals(emptyRef.message, (emptyPlan as Plan.Refused).reason)
                assertUtf8Equals(emptyRef.message, (emptyPlan as Plan.Refused).reason, "empty reason")
            }
        }
    }

    // ------------------------------------------------------------------
    // 3. analysis null when no encoding change
    // ------------------------------------------------------------------

    @Test
    fun analysisNullWhenNoEncodingChange() {
        val cases = listOf(plainAscii, alreadyGsm, curlyEmojiStaysUcs2, "", wsSpaces, wsNbsp)
        for (text in cases) {
            val a = CounterJoinOffer.analyze(text)
            assertFalse("fixture must not change encoding: " + text.take(40), a.changesEncoding)
            assertTrue("analysis must be null: " + text.take(40), adapter.analysis(text) == null)
        }

        // plain ASCII -> null
        assertTrue(adapter.analysis(plainAscii) == null)
        // already-GSM text with plain quotes/dashes -> null
        assertTrue(adapter.analysis(alreadyGsm) == null)
        // curly quotes + emoji stays UCS-2 -> null
        assertTrue(adapter.analysis(curlyEmojiStaysUcs2) == null)
        // empty string -> null
        assertTrue(adapter.analysis("") == null)
        // whitespace-only -> null when changesEncoding false (derived via analyze)
        assertTrue(adapter.analysis(wsSpaces) == null)
        assertTrue(adapter.analysis(wsNbsp) == null)
        for (text in cases) {
            assertTrue(
                (adapter.analysis(text) == null) == !CounterJoinOffer.analyze(text).changesEncoding
            )
        }
    }

    // ------------------------------------------------------------------
    // 4. offer numbers
    // ------------------------------------------------------------------

    @Test
    fun offerNumbersChangesEncoding() {
        // normal case: exact Ints
        for (text in listOf(normalMix, normalMany)) {
            val a = requireChangesEncoding(text)
            assertTrue("fixture piecesAfter >= 0", a.piecesAfter >= 0)
            assertTrue("fixture piecesBefore >= 0", a.piecesBefore >= 0)
            val an = adapter.analysis(text)
            assertTrue("analysis must not be null", an != null)
            assertEquals(a.piecesAfter, an!!.sendsAsNPieces)
            assertEquals(a.piecesBefore, an.insteadOfMPieces)
        }

        // refused-after case (over cap): sendsAsNPieces == null, replacement still non-null FULL text
        val aAfter = requireChangesEncoding(refusedAfter)
        assertTrue("fixture piecesBefore >= 0", aAfter.piecesBefore >= 0)
        assertTrue("fixture must be refused after (over cap)", aAfter.piecesAfter < 0)
        val anAfter = adapter.analysis(refusedAfter)
        assertTrue("analysis must not be null even when refused after", anAfter != null)
        assertTrue(anAfter!!.sendsAsNPieces == null)
        assertEquals(aAfter.piecesBefore, anAfter.insteadOfMPieces)
        assertTrue("replacement must be non-null FULL text", anAfter.replacement != null)
        // FULL replaced text byte-exact even when sendsAsNPieces == null
        val mirrorAfter = forwardMirror(refusedAfter, aAfter.candidates)
        assertUtf8Equals(mirrorAfter, anAfter.replacement!!, "refused-after replacement FULL")
        assertEquals(mirrorAfter, anAfter.replacement)

        // refused-before case: insteadOfMPieces == 0
        val aBefore = requireChangesEncoding(refusedBefore)
        assertTrue("fixture must be refused before", aBefore.piecesBefore < 0)
        assertTrue("fixture piecesAfter >= 0", aBefore.piecesAfter >= 0)
        val anBefore = adapter.analysis(refusedBefore)
        assertTrue("analysis must not be null", anBefore != null)
        assertEquals(0, anBefore!!.insteadOfMPieces)
        assertEquals(aBefore.piecesAfter, anBefore.sendsAsNPieces)
        assertTrue("replacement must be non-null FULL text", anBefore.replacement != null)

        // formula mapping for the cheap texts; refusedAfter already asserted above
        for (text in listOf(normalMix, normalMany, refusedBefore)) {
            val a = requireChangesEncoding(text)
            val an = adapter.analysis(text)
            assertTrue("analysis must not be null", an != null)
            val expectedSends = if (a.piecesAfter < 0) null else a.piecesAfter
            val expectedInstead = if (a.piecesBefore < 0) 0 else a.piecesBefore
            if (expectedSends == null) {
                assertTrue(an!!.sendsAsNPieces == null)
            } else {
                assertEquals(expectedSends, an!!.sendsAsNPieces)
            }
            assertEquals(expectedInstead, an.insteadOfMPieces)
            assertTrue("replacement non-null whenever analysis != null", an.replacement != null)
        }
    }

    // ------------------------------------------------------------------
    // 5. replacement multi-candidate byte-exact mirror
    // ------------------------------------------------------------------

    @Test
    fun replacementMirrorMultiCandidateByteExact() {
        val multi = listOf(handA, handB, tableMix, allTable, normalMix)

        for (text in multi) {
            val a = requireChangesEncoding(text)
            val an = adapter.analysis(text)
            assertTrue("analysis must not be null", an != null)
            assertTrue("replacement != null whenever analysis != null", an!!.replacement != null)

            // replicate the mirror loop exactly using EXPOSED a.candidates
            val mirror = forwardMirror(text, a.candidates)
            assertUtf8Equals(mirror, an.replacement!!, "mirror replacement")
            assertEquals(mirror, an.replacement)

            // replacement is the FULL text: every replaceable char gone, plain equivalents present
            for (c in a.candidates) {
                assertTrue(
                    "replaceable char must be gone: " + c.from.codePointAt(0).toString(16),
                    an.replacement.indexOf(c.from) < 0
                )
                assertTrue(
                    "plain equivalent must be present",
                    an.replacement.contains(c.to)
                )
            }
            // non-replaceable parts byte-identical: full-text equality already byte-exact above
        }

        // hand-computed expected plain-text strings asserted byte-exact (at least two multi-candidate texts)
        val aHand = requireChangesEncoding(handA)
        val anHand = adapter.analysis(handA)
        assertTrue(anHand != null && anHand.replacement != null)
        assertUtf8Equals(expectedA, anHand!!.replacement!!, "hand-computed A")
        assertEquals(expectedA, anHand.replacement)

        val bHand = requireChangesEncoding(handB)
        val anB = adapter.analysis(handB)
        assertTrue(anB != null && anB.replacement != null)
        assertUtf8Equals(expectedB, anB!!.replacement!!, "hand-computed B")
        assertEquals(expectedB, anB.replacement)
    }

    // ------------------------------------------------------------------
    // 6. cross-check mirror against CounterJoinOffer.analyze internals indirectly
    // ------------------------------------------------------------------

    @Test
    fun crossCheckMirrorAgainstAnalyzeInternals() {
        val texts = listOf(normalMix, normalMany, refusedAfter, refusedBefore, handA, handB, tableMix, allTable)
        for (text in texts) {
            val a = requireChangesEncoding(text)
            val an = adapter.analysis(text)
            assertTrue("analysis must not be null", an != null)
            assertTrue("replacement must not be null", an!!.replacement != null)
            val repl = an.replacement!!

            // encoding assert always: proves the mirror equals analyze internal replaced
            assertTrue(
                "encodingAfter must match replacement encodability",
                Gsm7.isGsm7Encodable(repl) == (a.encodingAfter == Encoding.GSM7)
            )

            if (a.piecesAfter >= 0) {
                val rs = CounterJoinSplitter().split(repl)
                assertTrue("split(replacement) must be Ok", rs is SplitResult.Ok)
                assertEquals(a.piecesAfter, (rs as SplitResult.Ok).pieces.size)
            }
            // piecesAfter < 0: skip the size assert, keep the encoding assert above
        }
    }

    // ------------------------------------------------------------------
    // 7. order-independence spot check
    // ------------------------------------------------------------------

    @Test
    fun orderIndependenceSpotCheck() {
        val text = allTable
        val a = requireChangesEncoding(text)
        val an = adapter.analysis(text)
        assertTrue("analysis must not be null", an != null)
        assertTrue("replacement must not be null", an!!.replacement != null)

        val forward = forwardMirror(text, a.candidates)
        assertUtf8Equals(forward, an.replacement!!, "forward mirror")

        // reverse candidate order application: order-independence pinned - the
        // scratch result must equal the forward mirror byte-for-byte.
        var scratch = text
        for (c in a.candidates.reversed()) {
            scratch = scratch.replace(c.from, c.to)
        }
        assertEquals("reverse-order application must equal forward mirror", forward, scratch)
        assertEquals(forward, an.replacement)
        assertUtf8Equals(forward, an.replacement!!, "adapter equals forward mirror")
    }
}
