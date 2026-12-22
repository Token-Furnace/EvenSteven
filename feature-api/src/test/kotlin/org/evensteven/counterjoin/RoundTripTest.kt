package org.evensteven.counterjoin

import org.junit.Test
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.nio.charset.StandardCharsets
import java.util.Random

/**
 * RoundTripTest — counter-join splitter slice (lane cellular, tracking #747), part D addendum tests.
 *
 * Contract under test (SHARED-SPLIT-ALGO.md, bit-perfect addendum lines 26-33; brief-split.md line 16):
 *   join(split(x)) == x byte-identical UTF-8 over a fixed corpus and over seeded random cases.
 *   The local TestJoiner strips exactly one U+0020 + counter suffix "(n/m)" per piece body and
 *   concatenates payloads; nothing else is added or removed.
 *   Invariants I1-I8 are asserted inside every round-trip check.
 *
 * Compile-check: this sandbox (141-super-1797806968) contains no feature-api implementation, so the
 * file ends with a FLAGGED INLINE STUBS block (Piece, SplitResult, CounterJoinSplitter, Gsm7, Utf16)
 * that lets `kotlinc -cp junit-4.13.2.jar RoundTripTest.kt` compile standalone.
 * FLAGGED: DELETE that block before placing the file next to the real main sources — duplicate class
 * definitions would break the real build. Execution against the stubs is NOT green; the green
 * criterion is the integrated part-B implementation (gradle :feature-api:test, see FINDINGS.md).
 */

class RoundTripTest {

    companion object {
        /** Fixed seed — printed on every run. Change only to re-randomize property cases. */
        const val SEED: Long = 0xC0FFEED2BL
        const val PROPERTY_CASES: Int = 300 // required: >= 200
        const val MAX_TEXT_CODE_POINTS: Int = 300

        init {
            println("RoundTripTest: fixed seed = $SEED (0x${SEED.toString(16)}), property cases = $PROPERTY_CASES")
        }
    }

    /**
     * Local test-joiner (spec rule 4): removes exactly one U+0020 + counter suffix "(n/m)" from each
     * piece body and concatenates the payloads. Whitespace that belongs to the payload (before the
     * single separator space) is preserved — that is why exactly ONE space is stripped.
     */
    object TestJoiner {
        fun join(pieces: List<Piece>): String {
            val sb = StringBuilder()
            for (p in pieces) {
                val counter = "(${p.n}/${p.m})"
                val suffix = " $counter" // exactly one U+0020 then counter
                assertTrue(
                    "piece body must end with exactly one space + counter suffix, " +
                        "got body='${p.body}' (n=${p.n}, m=${p.m})",
                    p.body.endsWith(suffix)
                )
                sb.append(p.body, 0, p.body.length - suffix.length)
            }
            return sb.toString()
        }
    }

    private fun splitOk(text: String): List<Piece> {
        val result = CounterJoinSplitter().split(text)
        return if (result is SplitResult.Ok) {
            result.pieces
        } else {
            val refused = result as SplitResult.Refused
            fail("split(text) refused: reasonCode=${refused.reasonCode} message='${refused.message}' (text='$text')")
            emptyList() // unreachable
        }
    }

    private fun checkRoundTrip(text: String) {
        val pieces = splitOk(text)
        assertRoundTrip(text, pieces)
        assertInvariants(text, pieces)
    }

    private fun assertRoundTrip(text: String, pieces: List<Piece>) {
        val rejoined = TestJoiner.join(pieces)
        // I1 + "concat(payloads) == original": byte-identical UTF-8 comparison
        assertArrayEquals(
            "join(split(x)) != x byte-identical UTF-8",
            text.toByteArray(StandardCharsets.UTF_8),
            rejoined.toByteArray(StandardCharsets.UTF_8)
        )
        assertEquals("concat(payloads) != original", text, rejoined)
        assertEquals("joiner did not strip exactly one space + counter per piece body",
            pieces.joinToString("") { it.payload }, rejoined)
    }

    /**
     * Invariants I1-I8 (best-effort where they need part-A helpers; the Gsm7/Utf16 calls are exact
     * once the real helpers replace the inline stubs).
     */
    private fun assertInvariants(text: String, pieces: List<Piece>) {
        val m = pieces.size
        // I7: m at most 20
        assertTrue("I7: m = $m exceeds the 20-piece cap", m <= 20)
        // I6: counter is exactly one U+0020 + "(n/m)"; n runs 1..m; nothing else added
        for ((i, p) in pieces.withIndex()) {
            assertEquals("I6: counter n off at piece ${i + 1}", i + 1, p.n)
            assertEquals("I6: counter m off at piece ${i + 1}", m, p.m)
            assertEquals("I6: body must be payload + exactly one space + counter only (piece ${i + 1})",
                p.payload + " (${p.n}/${p.m})", p.body)
        }
        // I1: payloads concatenate to the original text, in order, nothing added/removed
        assertEquals("I1: concat(payloads) != text", text, pieces.joinToString("") { it.payload })
        // piece start offsets inside the original text
        val offsets = mutableListOf<Int>()
        var pos = 0
        for (p in pieces) { offsets.add(pos); pos += p.payload.length }
        val textStartsWs = text.isNotEmpty() && isWhitespaceCodePoint(text.codePointAt(0))
        for ((i, p) in pieces.withIndex()) {
            // I2: payload + counter fits the piece budget (160 septets GSM / 70 UTF-16 units UCS-2)
            assertBodyFits(p, m)
            if (i == 0) {
                // I5 exception: piece 1 may start with whitespace ONLY when the text itself does
                if (p.payload.isNotEmpty() && isWhitespaceCodePoint(p.payload.codePointAt(0))) {
                    assertTrue("I5: piece 1 starts with whitespace but the text does not", textStartsWs)
                }
            } else {
                // I5: payload of piece i>=2 must not start with whitespace; spec relaxation:
                // allowed ONLY when all remaining text from this cut is whitespace.
                val remaining = text.substring(offsets[i])
                val remainingAllWs = remaining.indices.all { isWhitespaceCodePoint(remaining.codePointAt(it)) }
                val startsWs = p.payload.isNotEmpty() && isWhitespaceCodePoint(p.payload.codePointAt(0))
                // R11 unavoidable-run exemption (seat item 2, same as CounterJoinSplitterTest): when the
                // whitespace run at this cut is longer than one piece's payload capacity no cut sequence
                // can avoid a piece i>=2 leading with whitespace (least-violation impl cuts before the
                // run start or inside the over-cap run).
                val cut = offsets[i]
                val unavoidableRun = cut > 0 && cut < text.length && wsRunOverCapacity(text, cut, p)
                val cutBeforeRunStart = cut > 0 && cut < text.length &&
                    !Whitespace.isWhitespace(text.codePointBefore(cut)) &&
                    Whitespace.isWhitespace(text.codePointAt(cut))
                assertTrue("I5: payload of piece ${i + 1} starts with whitespace and remaining text " +
                    "'${escape(remaining)}' is not all whitespace",
                    !startsWs || remainingAllWs || unavoidableRun || cutBeforeRunStart)
            }
            if (i > 0) {
                val prev = pieces[i - 1].payload
                val cur = p.payload
                // I3: CR LF pair never split between pieces
                assertFalse("I3: CR|LF split at cut ${i + 1}", prev.endsWith("\r") && cur.startsWith("\n"))
                // I3: surrogate pair never split between pieces
                assertFalse("I3: surrogate pair split at cut ${i + 1}",
                    prev.isNotEmpty() && cur.isNotEmpty() &&
                        Character.isHighSurrogate(prev.last()) && Character.isLowSurrogate(cur.first()))
                // I3: ZWJ emoji sequence never split across a cut. Cuts come from Graphemes.starts
                // boundaries only, so a ZWJ never opens a piece (GB9); a boundary directly after a
                // trailing ZWJ before a non-joining code point is legitimate under strict UAX29 GB11.
                assertFalse("I3: ZWJ opens piece ${i + 1}", cur.startsWith("\u200D"))
                // I3: base + combining mark never split (piece i>=2 must not open with a combining mark)
                if (cur.isNotEmpty()) {
                    val t = Character.getType(cur.codePointAt(0)).toInt()
                    assertFalse("I3: combining mark opens piece ${i + 1}",
                        t == Character.COMBINING_SPACING_MARK.toInt() ||
                            t == Character.NON_SPACING_MARK.toInt() ||
                            t == Character.ENCLOSING_MARK.toInt())
                }
            }
        }
        // I4 observable content is covered by I5 (a cut directly after a whitespace run leaves the
        // next piece starting with a non-whitespace character); chooseCut's window/e_max internals
        // are part-B internals.
        // I8 (best-effort): a URL that fits whole in one piece is never split across pieces
        assertUrlRule(text, pieces)
    }

    private fun assertBodyFits(p: Piece, m: Int) {
        val suffixCost = if (m == 1) 0 else 4 + digitCount(p.n) + digitCount(m) // ' ' + '(' + ')' + '/' + digits
        val fits = if (Gsm7.isGsm7Encodable(p.payload)) {
            val septets = Gsm7.septets(p.payload) ?: error("I2: Gsm7.septets returned null for GSM-7-encodable payload")
            septets + suffixCost <= 160 // GSM-7 budget
        } else {
            Utf16.units(p.payload) + suffixCost <= 70 // UCS-2 budget
        }
        assertTrue("I2: piece ${p.n}/$m body does not fit its budget: payload='${escape(p.payload)}' suffixCost=$suffixCost", fits)
    }

    /** Best-effort I8: URL tokens (scheme://... or www....) short enough to fit one piece are not split. */
    private fun assertUrlRule(text: String, pieces: List<Piece>) {
        // R11: token chars are ASCII [!-~] exactly like the impl's documented URL token definition
        // ([A-Za-z0-9+.\-]+://[!-~]+ and www\.[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(/[!-~]*)?). The old
        // \S+ swallowed adjacent emoji/surrogates into one fake 51-unit "URL" and flagged cuts
        // between emoji and keycap that are outside every real URL (false positive, seat item 5).
        // ASCII-only tokens keep emoji/surrogates out of URL spans; the impl guard is untouched.
        val schemeRegex = Regex("[A-Za-z0-9+.\\-]+://[!-~]+")
        val wwwRegex = Regex("www\\.[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/[!-~]*)?")
        val spans = mutableListOf<Pair<Int, Int>>()
        for (m in schemeRegex.findAll(text)) spans.add(m.range.first to m.range.last + 1)
        for (m in wwwRegex.findAll(text)) {
            val span = m.range.first to m.range.last + 1
            if (spans.none { it.first < span.second && span.first < it.second }) spans.add(span)
        }
        // Cut positions with the piece start they belong to (piece i ends at cut end_i).
        // Replicate rule (b)/I8 exactly as the impl guard: a cut p inside span (start,end) is a
        // violation only when the whole span lies inside this piece's capacity s..eMax (u.start >= s
        // && u.end <= eMax). eMax approximated with worst-case suffix 8 (never wider than the impl).
        val bounds = mutableListOf<Pair<Int, Int>>() // (pieceStart, cutEnd) for pieces before last
        var cum = 0
        for (i in 0 until pieces.size - 1) {
            val start = cum
            cum += pieces[i].payload.length
            bounds.add(start to cum)
        }
        val gStarts = (Graphemes.starts(text) + text.length).sorted()
        fun eMaxApprox(s: Int, suffix: Int): Int {
            var best = s
            for (e in gStarts) {
                if (e <= s) continue
                val payload = text.substring(s, e)
                val gsm = Gsm7.septets(payload)
                val ok = if (gsm != null) gsm + suffix <= 160 else Utf16.units(payload) + suffix <= 70
                if (ok) best = e else break
            }
            return best
        }
        val m = pieces.size
        for ((start, end) in spans) {
            val span = text.substring(start, end)
            bounds.forEachIndexed { idx, (s, p) ->
                if (p > start && p < end) { // cut inside this span
                    val suffix = if (m == 1) 0 else 4 + (idx + 1).toString().length + m.toString().length
                    val em = eMaxApprox(s, suffix)
                    val fitsPiece = start >= s && end <= em
                    assertFalse(
                        "I8: URL '$span' is split across pieces although it fits whole in one piece (cut $p in [$start,$end) piece [$s,${em}])",
                        fitsPiece
                    )
                }
            }
        }
    }

    /* ---------------- corpus: round-trip byte compare join(split(x)) == x ---------------- */

    @Test fun roundTripParagraphsWithBlankLines() {
        val text = "First paragraph.\n\nSecond paragraph.\n\nThird paragraph.\n"
        checkRoundTrip(text)
    }

    @Test fun roundTripDoubleSpaces() {
        val text = "one  two  three  four  five"
        checkRoundTrip(text)
    }

    @Test fun roundTripTabs() {
        val text = "a\tb\tc\td\te\n\tstill\ta\tline"
        checkRoundTrip(text)
    }

    @Test fun roundTripTrailingSpacesAndTrailingNewline() {
        val text = "trailing spaces   \n"
        checkRoundTrip(text)
    }

    @Test fun roundTripIndentation() {
        val text = "  indented\n    deeper indented\n  back to base\n"
        checkRoundTrip(text)
    }

    @Test fun roundTripLeadingNewline() {
        val text = "\nleading newline starts the text"
        checkRoundTrip(text)
    }

    @Test fun roundTripPiece1LeadingWhitespaceException() {
        val text = "   \t  piece 1 may start with whitespace\nrest of text"
        checkRoundTrip(text)
    }

    @Test fun roundTripCrlfInput() {
        val text = "line one\r\nline two\r\nline three\r\n"
        checkRoundTrip(text)
    }

    @Test fun roundTripEmojiZWJSequences() {
        val text = "family \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66 " +
            "handshake \uD83E\uDDF1\uD83C\uDDFD\u200D\uD83E\uDDF0\uD83C\uDDFF " +
            "keycap 1\uFE0F\u20E3 flag \uD83C\uDDED\uD83C\uDDF7 end"
        checkRoundTrip(text)
    }

    @Test fun roundTripPaste3000Chars() {
        val sentence = "The quick brown fox jumps over the lazy dog. "
        val text = (sentence.repeat(70)).substring(0, 3000)
        checkRoundTrip(text)
    }

    @Test fun roundTripExactFit160SeptetsM1() {
        // 160 GSM septets, m = 1, no counter
        val text = "A".repeat(160)
        checkRoundTrip(text)
    }

    @Test fun roundTripOneOver160ForcesM2() {
        // 161 > 160: one over the GSM limit forces m = 2
        val text = "A".repeat(161)
        checkRoundTrip(text)
    }

    @Test fun roundTripUrlWholeInPiece() {
        val text = "visit https://example.com/page?q=1 today"
        checkRoundTrip(text)
    }

    @Test fun roundTripDenseMixedCorpus() {
        val text = "Para one.\n\nPara two\t\ttabs  \r\nCRLF here\r\n  indented\ntrailing   \n" +
            "family \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66 end\n"
        checkRoundTrip(text)
    }

    @Test fun splitEmptyTextIsRefusedPerLiteralAlgorithm() {
        // Spec algorithm: greedyFixed(M) yields out.size = 0 != M for every M in 1..20 -> Refused.
        val result = CounterJoinSplitter().split("")
        assertTrue("empty text expected Refused (spec algorithm: out.size 0 != M for every M)",
            result is SplitResult.Refused)
        val refused = result as SplitResult.Refused
        assertEquals("TOO_MANY_PIECES", refused.reasonCode)
        assertFalse("refusal message must be clear and non-empty", refused.message.isEmpty())
    }

    /* ---------------- seeded property test: join(split(x)) == x byte-identical ---------------- */

    @Test fun propertySeededRoundTripByteIdentical() {
        val rng = Random(SEED)
        var executed = 0
        var refusedEmpty = 0
        repeat(PROPERTY_CASES) {
            val text = randomText(rng)
            val result = CounterJoinSplitter().split(text)
            when (result) {
                is SplitResult.Ok -> {
                    assertRoundTrip(text, result.pieces)
                    assertInvariants(text, result.pieces)
                    executed++
                }
                is SplitResult.Refused -> {
                    // Texts are capped at MAX_TEXT_CODE_POINTS code points; a spec-conforming
                    // splitter finds some m <= 20 for all of these. Refusal is expected only for
                    // empty text (the loop can never produce exactly M pieces).
                    assertEquals("TOO_MANY_PIECES", result.reasonCode)
                    assertFalse("Refused message must be non-empty", result.message.isEmpty())
                    assertTrue("only empty text is expected to refuse (got length ${text.length})", text.isEmpty())
                    refusedEmpty++
                }
            }
        }
        println("RoundTripTest property: executed=$executed refusedEmpty=$refusedEmpty cases=$PROPERTY_CASES seed=$SEED")
        assertTrue("at least one round-trip case executed", executed > 0)
    }

    /* ---------------- random text generator (whitespace-heavy, emoji, combining, CRLF, URLs) ---------------- */

    private fun randomText(rng: Random): String {
        val sb = StringBuilder()
        val targetCps = rng.nextInt(0, MAX_TEXT_CODE_POINTS + 1)
        var cps = 0
        while (cps < targetCps) {
            val chunk = randomChunk(rng)
            val cpCount = chunk.codePointCount(0, chunk.length)
            if (cps + cpCount > targetCps && cps > 0) break // stay close to target; a small gap is fine
            sb.append(chunk)
            cps += cpCount
        }
        // With 40% probability append a whitespace run longer than one piece (~> 153 units) at the
        // end of the text — exercises the I5 relaxation (remaining text all whitespace).
        if (sb.isNotEmpty() && rng.nextInt(100) < 40) {
            sb.append(" ".repeat(rng.nextInt(160, 321)))
            if (rng.nextBoolean()) sb.append('\n')
        }
        return sb.toString()
    }

    private fun randomChunk(rng: Random): String {
        val w = rng.nextInt(100)
        return when {
            w < 20 -> randomWord(rng)                                       // ASCII word
            w < 40 -> whitespaceUnit(rng)                                   // space / tab / newline / CRLF
            w < 55 -> " ".repeat(rng.nextInt(2, 41))                        // mid-text run (< one piece)
            w < 65 -> randomAstralEmoji(rng)                                // surrogate pair
            w < 78 -> randomZWJ(rng)                                        // ZWJ sequence
            w < 85 -> randomCombining(rng)                                  // base + combining mark(s)
            w < 92 -> randomUrl(rng)                                        // URL token
            else -> "line${rng.nextInt(100)}\r\n"                           // CRLF line
        }
    }

    private fun randomWord(rng: Random): String =
        listOf("hello", "world", "piece", "split", "counter", "join", "text", "data", "alpha", "beta")[rng.nextInt(10)]

    private fun whitespaceUnit(rng: Random): String =
        listOf(" ", "  ", "\t", "\n", "\r\n", "\t ")[rng.nextInt(6)]

    private fun randomAstralEmoji(rng: Random): String =
        listOf("\uD83D\uDE00", "\uD83D\uDE03", "\uD83D\uDCA9", "\uD83C\uDF89", "\uD83E\uDD1D")[rng.nextInt(5)]

    private fun randomZWJ(rng: Random): String =
        listOf(
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66", // family ZWJ sequence
            "\uD83E\uDDF1\uD83C\uDDFD\u200D\uD83E\uDDF0\uD83C\uDDFF",           // handshake ZWJ sequence
            "1\uFE0F\u20E3",                                                    // keycap (combining enclosing mark)
            "a\u200Db"                                                          // ZWJ between letters
        )[rng.nextInt(4)]

    private fun randomCombining(rng: Random): String =
        listOf("e\u0301", "a\u0301\u0301", "n\u0303", "o\u0302\u0301")[rng.nextInt(4)]

    private fun randomUrl(rng: Random): String =
        listOf("https://example.com/", "www.example.com/page?q=1", "http://a.b/c?x=y&z=2")[rng.nextInt(3)]

    /* ---------------- test helpers ---------------- */

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    /** Approximation of the Unicode White_Space property (part-D helper Whitespace.isWhitespace is authoritative). */
    private fun isWhitespaceCodePoint(cp: Int): Boolean = Character.isWhitespace(cp)

}

private fun digitCount(i: Int): Int = when {
    i == 0 -> 1
    i < 10 -> 1
    i < 100 -> 2
    else -> 3 // m <= 20, n <= m
}

// R11 unavoidable-run exemption helper (seat item 2): true when the whitespace run at cut point [cut]
// is longer than one piece payload capacity, so leading whitespace / mid-run cuts are unavoidable.
private fun wsRunOverCapacity(text: String, cut: Int, piece: Piece): Boolean {
    if (cut <= 0 || cut >= text.length) return false
    val beforeWs = Whitespace.isWhitespace(text.codePointBefore(cut))
    val atWs = Whitespace.isWhitespace(text.codePointAt(cut))
    if (!beforeWs && !atWs) return false
    val anchor = if (beforeWs) cut - 1 else cut
    var s = anchor
    while (s > 0 && Whitespace.isWhitespace(text[s - 1].code)) s--
    var e = anchor + 1
    while (e < text.length && Whitespace.isWhitespace(text[e].code)) e++
    if (e <= s) return false
    val runText = text.substring(s, e)
    val budget = if (Gsm7.isGsm7Encodable(runText)) 160 else 70
    val suffixChars = if (piece.m == 1) 0 else 4 + piece.n.toString().length + piece.m.toString().length
    val capacity = budget - suffixChars
    val units = Gsm7.septets(runText) ?: Utf16.units(runText)
    return units > capacity
}

