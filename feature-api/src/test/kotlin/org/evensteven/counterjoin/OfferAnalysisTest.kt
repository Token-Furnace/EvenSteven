package org.evensteven.counterjoin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offer analysis tests for counter-join slice (tracking #747).
 * Spec: SHARED-SPLIT-ALGO.md "Offer analysis (part C owns)" + Tests section.
 */
class OfferAnalysisTest {

    @Test
    fun curlyQuotes_detected() {
        val text = "He said \u2018hello\u2019 and \u201Cworld\u201D"
        val a = CounterJoinOffer.analyze(text)
        val froms = a.candidates.map { it.from }.toSet()
        assertTrue("should detect left single quote", froms.contains("\u2018"))
        assertTrue("should detect right single quote", froms.contains("\u2019"))
        assertTrue("should detect left double quote", froms.contains("\u201C"))
        assertTrue("should detect right double quote", froms.contains("\u201D"))
        // replacements
        val map = a.candidates.associate { it.from to it.to }
        assertEquals("'", map["\u2018"])
        assertEquals("'", map["\u2019"])
        assertEquals("\"", map["\u201C"])
        assertEquals("\"", map["\u201D"])
    }

    @Test
    fun longDashes_detected() {
        val text = "a \u2013 b \u2014 c \u2010 d \u2011 e \u2012 f \u2212 g"
        val a = CounterJoinOffer.analyze(text)
        val map = a.candidates.associate { it.from to it.to }
        assertEquals("-", map["\u2013"])  // en dash
        assertEquals("--", map["\u2014"]) // em dash
        assertEquals("-", map["\u2010"])  // hyphen
        assertEquals("-", map["\u2011"])  // non-breaking hyphen
        assertEquals("-", map["\u2012"])  // figure dash
        assertEquals("-", map["\u2212"])  // minus sign
    }

    @Test
    fun ellipsisAndOtherReplacements_detected() {
        val text = "Wait\u2026 \u201Ahi\u201E \u2039x\u203A \u00ABy\u00BB"
        val a = CounterJoinOffer.analyze(text)
        val map = a.candidates.associate { it.from to it.to }
        assertEquals("...", map["\u2026"])
        assertEquals(",", map["\u201A"])
        assertEquals("\"", map["\u201E"])
        assertEquals("<", map["\u2039"])
        assertEquals(">", map["\u203A"])
        assertEquals("<<", map["\u00AB"])
        assertEquals(">>", map["\u00BB"])
    }

    @Test
    fun noCandidateText_emptyCandidates_changesEncodingFalse() {
        val text = "Plain ASCII only, nothing fancy."
        val a = CounterJoinOffer.analyze(text)
        assertTrue("no candidates expected", a.candidates.isEmpty())
        assertFalse("changesEncoding must be false when no candidates", a.changesEncoding)
        assertEquals(Encoding.GSM7, a.encodingBefore)
        assertEquals(Encoding.GSM7, a.encodingAfter)
    }

    @Test
    fun changesEncoding_true_whenCurlyQuotesMakeItNonGsmButReplacementsAreGsm() {
        // Curly quotes are non-GSM; replacing with plain ASCII makes it GSM.
        val text = "\u201CHello\u201D"
        val a = CounterJoinOffer.analyze(text)
        assertTrue("candidates should be present", a.candidates.isNotEmpty())
        assertEquals(Encoding.UCS2, a.encodingBefore)
        assertEquals(Encoding.GSM7, a.encodingAfter)
        assertTrue("changesEncoding should be true", a.changesEncoding)
    }

    @Test
    fun changesEncoding_false_whenTextRemainsNonGsmAfterReplacement() {
        // Contains curly quote (replaceable) but also an emoji (non-GSM, not replaceable)
        val text = "\u201CHello\u201D 😀"
        val a = CounterJoinOffer.analyze(text)
        assertTrue("candidates should still list the curly quotes", a.candidates.isNotEmpty())
        assertEquals(Encoding.UCS2, a.encodingBefore)
        assertEquals(Encoding.UCS2, a.encodingAfter)
        assertFalse("changesEncoding must be false because emoji keeps it UCS-2", a.changesEncoding)
    }

    @Test
    fun changesEncoding_false_whenAlreadyGsm() {
        val text = "Already GSM 'hello' - fine."
        val a = CounterJoinOffer.analyze(text)
        assertTrue(a.candidates.isEmpty())
        assertEquals(Encoding.GSM7, a.encodingBefore)
        assertFalse(a.changesEncoding)
    }

    @Test
    fun countsBeforeAfter_reported() {
        // Make a text that is UCS-2 because of curly quotes and long enough to split differently.
        // 70 UCS-2 units max per piece (suffix 6 for 1/1). Build a string of 100 chars with curly quotes.
        val body = "\u201C" + "a".repeat(98) + "\u201D" // 100 chars, non-GSM due to quotes => UCS-2
        val a = CounterJoinOffer.analyze(body)
        assertTrue("piecesBefore should be > 1 for 100 UCS-2 units", a.piecesBefore > 1)
        assertTrue("piecesAfter should be >= 1", a.piecesAfter >= 1)
        // After replacement it's GSM, 100 ASCII chars fits in 1 GSM piece (100+6=106 <= 160)
        assertEquals("after replacement should fit in 1 GSM piece", 1, a.piecesAfter)
        assertTrue("before should be more pieces than after", a.piecesBefore > a.piecesAfter)
    }

    @Test
    fun refusedText_noCrash_countsMinusOne() {
        // Text that is over 20-piece cap even after? Or just over cap before.
        // 4000 UCS-2 chars will refuse (> 20*70)
        val text = "\u201C" + "é".repeat(4000) + "\u201D"
        val a = CounterJoinOffer.analyze(text)
        // Must not crash. piecesBefore may be -1 (Refused) depending on impl
        assertTrue("piecesBefore should be -1 or > 0", a.piecesBefore == -1 || a.piecesBefore > 0)
        // piecesAfter after replacing quotes still has é's so still UCS-2 and over cap
        assertTrue("piecesAfter should be -1 or > 0", a.piecesAfter == -1 || a.piecesAfter > 0)
        // no crash is the main assertion; candidates should still be detected
        assertTrue(a.candidates.isNotEmpty())
    }

    @Test
    fun candidatesOnlyForCharsPresent_orderOfFirstAppearance() {
        val text = "b \u2014 a \u2018 c \u2014" // em dash, left quote, em dash again
        val a = CounterJoinOffer.analyze(text)
        val froms = a.candidates.map { it.from }
        // em dash appears first, left quote second; em dash should not be duplicated
        assertEquals("\u2014", froms[0])
        assertEquals("\u2018", froms[1])
        assertEquals("should not duplicate candidates", 2, froms.size)
    }

    @Test
    fun emptyString_noCandidates_noCrash() {
        val a = CounterJoinOffer.analyze("")
        assertTrue(a.candidates.isEmpty())
        assertFalse(a.changesEncoding)
        assertEquals(Encoding.GSM7, a.encodingBefore)
    }
}
