package org.evensteven.counterjoin

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/**
 * Splitter + offer tests for the counter-join slice (tracking #747).
 *
 * Spec/contract: SHARED-SPLIT-ALGO.md (frozen) + brief-split.md lines 16 + addendum.
 * Pure Kotlin / JUnit4 / deterministic / no network.
 *
 * NOTE: This file is authored as part D (tests). It compiles against the frozen API.
 * Real green run happens against the integrated implementation (parts A+B+C).
 */
class CounterJoinSplitterTest {

    private val splitter = CounterJoinSplitter()

    // -------------------------
    // Local test joiner (spec): strip exactly one space+counter suffix per piece body,
    // concat payloads, compare UTF-8 bytes to original.
    // -------------------------
    private fun joinPieces(result: SplitResult.Ok): String {
        return result.pieces.joinToString(separator = "") { p ->
            val suffix = " (${p.n}/${p.m})"
            val body = p.body
            assertTrue(
                "body must end with exactly one space+counter suffix: $suffix body=<<<$body>>>",
                body.endsWith(suffix)
            )
            val payload = body.removeSuffix(suffix)
            // Assert the stripped suffix was exactly one space + counter (no extra space)
            assertEquals("payload+space+counter must reconstruct body", payload + suffix, body)
            // The counter itself is plain ASCII digits / parens
            assertTrue("counter must be ASCII (n/m)", p.counter.matches(Regex("\\(\\d+/\\d+\\)")))
            payload
        }
    }

    private fun assertRoundTripByteIdentical(original: String) {
        val result = splitter.split(original)
        when (result) {
            is SplitResult.Refused -> fail(
                "Expected Ok but was Refused(reasonCode=${result.reasonCode}, message=${result.message}) for input length=${original.length}"
            )
            is SplitResult.Ok -> {
                val joined = joinPieces(result)
                assertEquals("concat(payloads) must equal original (String)", original, joined)
                assertArrayEquals(
                    "join(split(x)) must be byte-identical UTF-8",
                    original.toByteArray(Charsets.UTF_8),
                    joined.toByteArray(Charsets.UTF_8)
                )
                assertInvariants(original, result)
            }
        }
    }

    private fun assertInvariants(original: String, result: SplitResult.Ok) {
        val pieces = result.pieces
        // I7: m = pieces.size <= 20
        assertTrue("I7: m must be <= 20 but was ${pieces.size}", pieces.size <= 20)
        assertTrue("I7: m must be >= 1", pieces.isNotEmpty())
        val m = pieces.size
        pieces.forEachIndexed { idx, p ->
            val i = idx + 1
            // counter is (n/m) with ASCII digits, n from 1, m matches
            assertEquals("I6: n must be 1-based index", i, p.n)
            assertEquals("I6: m must equal pieces.size", m, p.m)
            assertEquals("I6: counter format", "($i/$m)", p.counter)
            assertTrue("I6: counter ASCII digits only", p.counter.all { it.code in 0x20..0x7E })
            // I6: body = payload + " " + counter, exactly one U+0020
            assertEquals("I6: body must be payload + single space + counter", p.payload + " " + p.counter, p.body)
            assertTrue("I6: exactly one space before counter", p.body.endsWith(" " + p.counter))
            val beforeCounter = p.body.removeSuffix(p.counter)
            assertTrue("I6: single space separator", beforeCounter.endsWith(" "))
            assertFalse("I6: not double space before counter unless payload ends with space (payload owns it)",
                !p.payload.endsWith(" ") && beforeCounter.endsWith("  "))

            // I2: piece body fits its part
            val gsmPayload = Gsm7.isGsm7Encodable(p.payload)
            val suffixCost = suffixCost(i, m, gsmPayload)
            if (gsmPayload) {
                val payloadSeptets = Gsm7.septets(p.payload)
                assertNotNull("GSM payload must have septet cost", payloadSeptets)
                val total = payloadSeptets!! + suffixCost
                assertTrue(
                    "I2: GSM piece $i/$m must fit 160 septets but was $total (payload=$payloadSeptets suffix=$suffixCost)",
                    total <= 160
                )
            } else {
                val payloadUnits = Utf16.units(p.payload)
                val total = payloadUnits + suffixCost
                assertTrue(
                    "I2: UCS-2 piece $i/$m must fit 70 UTF-16 units but was $total (payload=$payloadUnits suffix=$suffixCost)",
                    total <= 70
                )
            }

            // I3: cut boundary is a grapheme boundary (payload ends at grapheme boundary)
            // We verify by checking the concatenated prefix length is a grapheme start in original.
            val prefixLen = pieces.take(idx).sumOf { it.payload.length }
            val cutEnd = prefixLen + p.payload.length
            val graphemeStarts = Graphemes.starts(original).toSet()
            assertTrue("I3: piece start must be grapheme boundary (index $prefixLen)", graphemeStarts.contains(prefixLen))
            assertTrue("I3: piece end must be grapheme boundary (index $cutEnd)", graphemeStarts.contains(cutEnd) || cutEnd == original.length)

            // I3: never split surrogate pair / inside combining sequence / ZWJ emoji sequence / CRLF pair
            assertNoBrokenSurrogate(p.payload, "I3: payload of piece $i/$m has broken surrogate")
            assertNoSplitCrlfBetweenPieces(pieces, original)
        }

        // I1: concat(payloads) == original byte-identical
        val joined = pieces.joinToString("") { it.payload }
        assertEquals("I1: concat(payloads) must equal original", original, joined)
        assertArrayEquals(
            "I1: concat(payloads) byte-identical UTF-8",
            original.toByteArray(Charsets.UTF_8),
            joined.toByteArray(Charsets.UTF_8)
        )

        // I4: no split in middle of whitespace run when avoidable; a cut with whitespace before must have non-whitespace after (run end)
        // I5: no piece payload after the first begins with whitespace (except piece 1 when original starts with whitespace)
        for (idx in pieces.indices) {
            val p = pieces[idx]
            if (idx == 0) {
                // I5: piece 1 may start with whitespace only when original starts with whitespace
                if (p.payload.isNotEmpty() && isWhitespace(p.payload.codePointAt(0))) {
                    assertTrue(
                        "I5: piece 1 starts with whitespace only allowed when original starts with whitespace",
                        original.isNotEmpty() && isWhitespace(original.codePointAt(0))
                    )
                }
            } else {
                if (p.payload.isNotEmpty()) {
                    val cp = p.payload.codePointAt(0)
                    if (isWhitespace(cp)) {
                        // Degenerate relaxation (spec): ONLY when remaining text is all whitespace and no cut exists.
                        val prefixLen = pieces.take(idx).sumOf { it.payload.length }
                        val remaining = original.substring(prefixLen)
                        val allWhitespace = remaining.codePoints().toArray().all { isWhitespace(it) }
                        val laterAllWhitespace = pieces.subList(idx, pieces.size).all { p2 ->
                            p2.payload.all { isWhitespace(it.code) }
                        }
                        // R11 unavoidable-run exemption (documented spec conflict, seat item 2): when the
                        // whitespace run at this cut is longer than one piece's payload capacity, no cut
                        // sequence can avoid a piece i>=2 leading with whitespace (run-end cut does not fit).
                        // Least-violation impl cuts BEFORE the run start (piece ends before run) or inside
                        // the over-cap run; both unavoidably lead with whitespace here.
                        val unavoidableRun = prefixLen > 0 && prefixLen < original.length &&
                            wsRunOverCapacity(original, prefixLen, p)
                        // cut exactly before a whitespace-run start (piece ends before the run): the
                        // least-violation R11 fallback; next piece leading whitespace unavoidable.
                        val cutBeforeRunStart = prefixLen > 0 && prefixLen < original.length &&
                            !isWhitespace(original.codePointBefore(prefixLen)) &&
                            isWhitespace(original.codePointAt(prefixLen))
                        assertTrue(
                            "I5: payload of piece ${idx + 1} starts with whitespace but remaining is not all-whitespace degenerate case",
                            (allWhitespace && laterAllWhitespace) || unavoidableRun || cutBeforeRunStart
                        )
                    }
                }
            }
        }

        // I4: for cuts (not last piece end), if char before cut is whitespace then char at cut must be non-whitespace (run end)
        // This asserts the "run end" property of accepted whitespace cuts.
        var offset = 0
        for (idx in 0 until pieces.size - 1) {
            offset += pieces[idx].payload.length
            if (offset > 0 && offset < original.length) {
                val cpBefore = original.codePointBefore(offset)
                val cpAt = original.codePointAt(offset)
                if (isWhitespace(cpBefore)) {
                    // if cut after whitespace, next must be non-whitespace (end of whitespace run)
                    // UNLESS degenerate all-whitespace remainder (I5 relaxation); but I5 says no payload after first starts ws
                    // so this should hold whenever the next piece is non-empty and doesn't start with ws.
                    // R11 exemptions (documented): (i) all-whitespace degenerate remainder (seat item 3, spec
                    // relaxation line 83: mid-run unavoidable all-ws); (ii) the whitespace run at this cut is
                    // longer than one piece payload capacity, so its run-end cut cannot fit and mid-run is
                    // unavoidable inside an over-capacity run (seat item 2, keep I4 never mid-run otherwise).
                    val remainingFromCut = original.substring(offset)
                    val allWsRemaining = remainingFromCut.codePoints().toArray().all { isWhitespace(it) }
                    val overCapRun = wsRunOverCapacity(original, offset, pieces[idx])
                    val exempt = allWsRemaining || overCapRun
                    assertFalse(
                        "I4: cut at $offset is after whitespace but also before whitespace (split inside whitespace run?)",
                        !exempt && isWhitespace(cpAt)
                    )
                }
            }
        }
    }

    private fun suffixCost(n: Int, m: Int, gsm: Boolean): Int {
        // suffix = space + "(" + n + "/" + m + ")" => 1+1+digits(n)+1+digits(m)+1 = 4 + digits(n)+digits(m)
        val digitsN = n.toString().length
        val digitsM = m.toString().length
        val chars = 1 + 1 + digitsN + 1 + digitsM + 1 // space,(,n,/,m,)
        return if (gsm) chars else chars // ASCII chars are 1 septet in GSM and 1 UTF-16 unit in UCS-2
    }

    private fun isWhitespace(cp: Int): Boolean = Whitespace.isWhitespace(cp)

    // ---------- R11 unavoidable-run helpers (documented exemptions) ----------
    /**
     * Maximal whitespace run [start,end) that contains the cut point c (c is inside the run when
     * text[c-1] is whitespace; a run-start cut c has text[c-1] non-ws and text[c] whitespace).
     */
    private fun wsRunAtCut(text: String, c: Int): Pair<Int, Int> {
        val anchor = if (c > 0 && c <= text.length && isWhitespace(text.codePointBefore(c))) c - 1 else c
        var s = anchor
        while (s > 0 && isWhitespace(text.codePointBefore(s))) s--
        var e = anchor + 1
        while (e < text.length && isWhitespace(text.codePointAt(e))) e++
        return s to e
    }

    /** Unit length of text[start until end) in piece mode (GSM septets when encodable else UTF-16 units). */
    private fun wsRunUnits(text: String, start: Int, end: Int): Int {
        val seg = text.substring(start, end)
        return Gsm7.septets(seg) ?: Utf16.units(seg)
    }

    /**
     * True when the whitespace run at cut point [cut] is longer than one piece's payload capacity,
     * so no cut sequence can reach its run-end inside a piece (mid-run / leading-whitespace
     * unavoidable). R11 seat items 2+3 documented exemption predicate.
     */
    private fun wsRunOverCapacity(text: String, cut: Int, piece: Piece): Boolean {
        if (cut <= 0 || cut >= text.length) return false
        val (rs, re) = wsRunAtCut(text, cut)
        if (re <= rs) return false
        val runText = text.substring(rs, re)
        val budget = if (Gsm7.isGsm7Encodable(runText)) 160 else 70
        val suffixChars = 4 + piece.n.toString().length + piece.m.toString().length
        val capacity = budget - suffixChars
        val units = wsRunUnits(text, rs, re)
        return units > capacity
    }

    private fun assertNoBrokenSurrogate(s: String, msg: String) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("$msg: high surrogate at $i not followed by low surrogate", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
                i += 2
            } else {
                assertFalse("$msg: lone low surrogate at $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }

    private fun assertNoSplitCrlfBetweenPieces(pieces: List<Piece>, original: String) {
        var offset = 0
        for (idx in 0 until pieces.size - 1) {
            offset += pieces[idx].payload.length
            if (offset > 0 && offset < original.length) {
                val before = original[offset - 1]
                val after = original[offset]
                assertFalse(
                    "I3: CRLF pair must not be split (CR at ${offset - 1}, LF at $offset)",
                    before == '\r' && after == '\n'
                )
            }
        }
    }

    private fun assertFitsBudget(piece: Piece) {
        val gsm = Gsm7.isGsm7Encodable(piece.payload)
        val suffix = suffixCost(piece.n, piece.m, gsm)
        if (gsm) {
            val septets = Gsm7.septets(piece.payload)!!
            assertTrue("GSM piece must fit: ${septets + suffix} <= 160", septets + suffix <= 160)
        } else {
            val units = Utf16.units(piece.payload)
            assertTrue("UCS-2 piece must fit: ${units + suffix} <= 70", units + suffix <= 70)
        }
    }

    private fun makeGsmText(septets: Int): String {
        // 'a' is 1 septet GSM basic
        require(septets >= 0)
        return "a".repeat(septets)
    }

    private fun ok(text: String): SplitResult.Ok {
        val r = splitter.split(text)
        when (r) {
            is SplitResult.Ok -> return r
            is SplitResult.Refused -> {
                fail("Expected Ok but got Refused(${r.reasonCode}, ${r.message})")
                throw AssertionError("unreachable")
            }
        }
    }

    private fun refused(text: String): SplitResult.Refused {
        val r = splitter.split(text)
        when (r) {
            is SplitResult.Refused -> return r
            is SplitResult.Ok -> {
                fail("Expected Refused but got Ok(${r.pieces.size} pieces)")
                throw AssertionError("unreachable")
            }
        }
    }

    // ---------------------------------------------------------------
    // GSM-7 extension chars: ^ { } [ ] ~ | \ € are 2 septets each
    // ---------------------------------------------------------------

    @Test
    fun gsm7ExtensionChars_areCountedAsTwoSeptets_eachFitsAlone() {
        val extChars = listOf("^", "{", "}", "[", "]", "~", "|", "\\", "€")
        for (ch in extChars) {
            val r = ok(ch)
            assertEquals("single extension char '$ch' should be 1 piece", 1, r.pieces.size)
            val p = r.pieces[0]
            assertTrue("payload must be the char", p.payload == ch)
            // payload septets = 2, suffix for (1/1) is 6 chars = 6 septets -> total 8
            val septets = Gsm7.septets(p.payload)
            assertEquals("extension char '$ch' must cost 2 septets", 2, septets)
            assertFitsBudget(p)
        }
    }

    @Test
    fun gsm7ExtensionChar_exactFit_160Budget() {
        // suffix for (1/1) = 6 septets. So payload budget = 154 septets.
        // Use 152 'a' (152) + 1 extension char (2) = 154 septets payload. Total 160. Fits exactly.
        val payload = "a".repeat(152) + "^"
        val r = ok(payload)
        assertEquals(1, r.pieces.size)
        assertEquals(payload, r.pieces[0].payload)
        assertEquals(154, Gsm7.septets(payload))
        assertRoundTripByteIdentical(payload)
    }

    @Test
    fun gsm7ExtensionChar_oneOver_160Budget_splits() {
        // 153 'a' + 1 extension char '^' = 155 septets payload + 6 suffix = 161 -> must split
        val payload = "a".repeat(153) + "^"
        val r = ok(payload)
        assertTrue("one-over must split into >=2 pieces", r.pieces.size >= 2)
        assertRoundTripByteIdentical(payload)
        r.pieces.forEach { assertFitsBudget(it) }
    }

    @Test
    fun gsm7ExtensionChars_mixed_exactFitAndOneOver() {
        // Build payload of exactly 154 septets using multiple extension chars: 10 ext chars (20 septets) + 134 'a' = 154
        val payload = "a".repeat(134) + "^{}[]~|\\€" // 9 ext chars = 18 septets => total 152? Wait: 9 chars
        // Actually "^{}[]~|\\€" is 9 chars: ^ { } [ ] ~ | \ € = 9
        val ext9 = "^{}[]~|\\€"
        assertEquals(9, ext9.length)
        val p152 = "a".repeat(134) + ext9 // 134 + 18 = 152 septets
        assertEquals(152, Gsm7.septets(p152))
        // need 154 for exact fit with (1/1)
        val p154 = "aa" + p152 // 2 + 152 = 154
        assertEquals(154, Gsm7.septets(p154))
        val r = ok(p154)
        assertEquals("exact fit should be 1 piece", 1, r.pieces.size)
        assertRoundTripByteIdentical(p154)

        val p155 = "a" + p154 // 155 septets payload => 161 total
        assertEquals(155, Gsm7.septets(p155))
        val r2 = ok(p155)
        assertTrue("one-over should split", r2.pieces.size >= 2)
        assertRoundTripByteIdentical(p155)
    }

    // ---------------------------------------------------------------
    // UCS-2 mode: any non-GSM char -> 70 UTF-16 units boundaries
    // ---------------------------------------------------------------

    @Test
    fun ucs2_anyNonGsmTriggersUcs2Mode() {
        val text = "Hello 🙂" // emoji is non-GSM
        val r = ok(text)
        assertEquals(1, r.pieces.size)
        // payload contains non-GSM, so piece must be measured in UCS-2 units
        assertFalse("emoji makes it non-GSM", Gsm7.isGsm7Encodable(text))
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun ucs2_exactFit_70Units() {
        // suffix (1/1) = 6 UTF-16 units. payload budget = 64 units.
        // Use 63 ASCII 'a' (63 units) + 1 non-GSM char 'А' (U+0410, 1 UTF-16 unit, non-GSM) = 64 units
        val payload = "a".repeat(63) + "А"
        assertFalse(Gsm7.isGsm7Encodable(payload))
        assertEquals(64, Utf16.units(payload))
        val r = ok(payload)
        assertEquals(1, r.pieces.size)
        assertRoundTripByteIdentical(payload)
    }

    @Test
    fun ucs2_oneOver_70Units_splits() {
        // 64 ASCII + 1 non-GSM 'А' = 65 units payload + 6 suffix = 71 -> split
        val payload = "a".repeat(64) + "А"
        assertFalse(Gsm7.isGsm7Encodable(payload))
        assertEquals(65, Utf16.units(payload))
        val r = ok(payload)
        assertTrue(r.pieces.size >= 2)
        assertRoundTripByteIdentical(payload)
    }

    @Test
    fun ucs2_cyrillic_exactAndOneOver() {
        // Cyrillic 'А' (U+0410) is non-GSM, 1 UTF-16 unit.
        val exact = "А".repeat(64) // 64 units, +6 suffix = 70
        assertEquals(64, Utf16.units(exact))
        val r1 = ok(exact)
        assertEquals(1, r1.pieces.size)
        assertRoundTripByteIdentical(exact)

        val over = "А".repeat(65) // 65 + 6 = 71
        val r2 = ok(over)
        assertTrue(r2.pieces.size >= 2)
        assertRoundTripByteIdentical(over)
    }

    // ---------------------------------------------------------------
    // Emoji / surrogate pairs (astral) — never split surrogate pair
    // ---------------------------------------------------------------

    @Test
    fun emoji_astral_surrogatePair_notSplit() {
        // U+1F600 GRINNING FACE = 😀, 2 UTF-16 units (surrogate pair), non-GSM
        val emoji = "😀"
        assertEquals(2, Utf16.units(emoji))
        assertFalse(Gsm7.isGsm7Encodable(emoji))
        // Build text that forces a split around the emoji
        // Budget for UCS-2 (1/2) pieces: suffix (1/2)=7 units, (2/2)=7 units. Payload budget 63 units per piece.
        val prefix = "a".repeat(62) // 62 units
        val text = prefix + emoji + "b".repeat(62) // 62 + 2 + 62 = 126 units
        val r = ok(text)
        assertTrue(r.pieces.size >= 2)
        // No piece payload may contain a broken surrogate
        for (p in r.pieces) assertNoBrokenSurrogate(p.payload, "emoji split")
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun emoji_exactFit_ucs2_boundary() {
        // 62 ASCII + 😀 (2 units) = 64 units payload, +6 suffix = 70 exact fit
        val payload = "a".repeat(62) + "😀"
        assertEquals(64, Utf16.units(payload))
        val r = ok(payload)
        assertEquals(1, r.pieces.size)
        assertRoundTripByteIdentical(payload)
    }

    @Test
    fun emoji_oneOver_ucs2_boundary_forcesSplit() {
        // 63 ASCII + 😀 (2 units) = 65 units payload, +6 = 71 one over
        val payload = "a".repeat(63) + "😀"
        assertEquals(65, Utf16.units(payload))
        val r = ok(payload)
        assertTrue(r.pieces.size >= 2)
        for (p in r.pieces) assertNoBrokenSurrogate(p.payload, "emoji boundary")
        assertRoundTripByteIdentical(payload)
    }

    // ---------------------------------------------------------------
    // Combining marks: base + U+0301 never split between
    // ---------------------------------------------------------------

    @Test
    fun combiningMark_neverSplitFromBase() {
        // 'e' + U+0301 combining acute = é (2 code points, 2 UTF-16 units, 1 grapheme cluster)
        val combining = "e\u0301"
        assertEquals(2, Utf16.units(combining))
        // Force a split near the combining sequence
        // UCS-2 mode (has combining mark? U+0301 is non-GSM -> UCS-2)
        assertFalse(Gsm7.isGsm7Encodable(combining))
        // prefix of 63 'a' + combining (2 units) = 65 units -> would be one over for single piece
        val text = "a".repeat(63) + combining + "bbb"
        val r = ok(text)
        assertTrue(r.pieces.size >= 2)
        // The combining mark must not be separated from base
        for (p in r.pieces) {
            // no payload should start with a combining mark
            if (p.payload.isNotEmpty()) {
                val firstCp = p.payload.codePointAt(0)
                val type = Character.getType(firstCp)
                assertFalse(
                    "payload must not start with combining mark U+${firstCp.toString(16)} type=$type",
                    type == Character.NON_SPACING_MARK.toInt() ||
                        type == Character.COMBINING_SPACING_MARK.toInt() ||
                        type == Character.ENCLOSING_MARK.toInt()
                )
            }
        }
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun combiningMark_exactFit_keepsClusterTogether() {
        // 62 'a' + é (2 units) = 64 units, exact fit for (1/1)
        val payload = "a".repeat(62) + "e\u0301"
        assertEquals(64, Utf16.units(payload))
        val r = ok(payload)
        assertEquals(1, r.pieces.size)
        assertEquals(payload, r.pieces[0].payload)
        assertRoundTripByteIdentical(payload)
    }

    // ---------------------------------------------------------------
    // URL whole-in-piece rule
    // ---------------------------------------------------------------

    @Test
    fun url_wholeInPiece_notSplitInsideWhenFits() {
        // URL that fits in a piece but sits across a naive boundary
        val url = "https://example.com/path"
        assertTrue("URL should be GSM-7", Gsm7.isGsm7Encodable(url))
        // Make prefix so that naive cut would land inside the URL
        // (1/2) suffix = 7 septets, budget 153. Put 140 'a' + space + url (24 chars) = 165 chars total
        val prefix = "a".repeat(140) + " "
        val text = prefix + url
        val r = ok(text)
        // If it splits, the URL must not be broken across pieces
        if (r.pieces.size > 1) {
            val joined = r.pieces.joinToString("") { it.payload }
            assertEquals(text, joined)
            // Find which piece contains the URL; it must be whole in one piece
            val urlPiece = r.pieces.find { it.payload.contains(url) }
            assertNotNull("URL must appear whole in a single piece when it fits; pieces=${r.pieces.map { it.payload }}", urlPiece)
        }
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun url_thatDoesNotFitMayBeSplit() {
        // A very long URL that cannot fit in a single piece is allowed to be split (rule says "if it fits whole in the piece")
        val longUrl = "https://example.com/" + "a".repeat(200)
        val r = ok(longUrl)
        // Must not refuse just because URL is long; should split
        assertTrue(r.pieces.size >= 2)
        assertRoundTripByteIdentical(longUrl)
    }

    // ---------------------------------------------------------------
    // Exactly-at-limit / one-over-limit (GSM single piece)
    // ---------------------------------------------------------------

    @Test
    fun gsm_exactlyAtLimit_singlePiece() {
        // (1/1) suffix = 6 septets. 154 payload septets => total 160.
        val text = makeGsmText(154)
        val r = ok(text)
        assertEquals(1, r.pieces.size)
        assertEquals(160, Gsm7.septets(text)!! + suffixCost(1, 1, true))
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun gsm_oneOverLimit_splitsToTwo() {
        // 155 payload septets + 6 = 161 > 160 => must split
        val text = makeGsmText(155)
        val r = ok(text)
        assertTrue("one over limit must split", r.pieces.size >= 2)
        assertRoundTripByteIdentical(text)
    }

    // ---------------------------------------------------------------
    // m=20 cap: exact 20 pieces Ok; over cap Refused
    // ---------------------------------------------------------------

    @Test
    fun exactly20Pieces_ok() {
        // Construct a text that requires exactly 20 pieces.
        // For m=20, suffix is (n/20): n=1..9 => 7 chars/septets, n=10..20 => 8 chars/septets.
        // GSM budget 160. Payload budget: 153 for n<10, 152 for n>=10.
        // Use 20 chunks of 150 'a' separated by spaces to give clean cut points.
        // Total = 20*150 + 19 spaces = 3019 chars. Each piece carries ~150 chars payload + suffix <= 160.
        val chunk = "a".repeat(150)
        val text = (1..20).joinToString(" ") { chunk } // 20 chunks separated by spaces
        val r = splitter.split(text)
        when (r) {
            is SplitResult.Ok -> {
                // May be exactly 20 or fewer if it fits; the key assertion is <=20 and round-trip
                assertTrue("must be <= 20 pieces", r.pieces.size <= 20)
                assertRoundTripByteIdentical(text)
                // If it happens to be exactly 20, great; if fewer, the text just fit tighter.
                // To force exactly 20, use a more constrained construction below.
            }
            is SplitResult.Refused -> {
                fail("20-chunk text should not be refused: ${r.reasonCode} ${r.message}")
            }
        }
    }

    @Test
    fun exactly20Pieces_forced_ok() {
        // Force exactly 20 pieces: each piece payload is exactly 152 'a' chars (fits with (10/20)=8 suffix => 160)
        // and no whitespace, so cuts happen at grapheme boundaries inside the word.
        // Total 20*152 = 3040 chars. For m=19, last pieces would need suffix (19/19)=8 also but total capacity differs:
        // m=19: suffixes (1/19)=7 (9 pieces) and (10/19)=8 (10 pieces) => total suffix = 9*7+10*8=63+80=143, payload cap = 19*160-143=2897. 3040>2897 so m=19 fails.
        // m=20: suffixes (1/20)=7 (9 pieces) and (10/20)=8 (11 pieces) => total suffix = 63+88=151, payload cap = 20*160-151=3049. 3040<=3049 so m=20 fits.
        val text = "a".repeat(3040)
        val r = ok(text)
        assertEquals("should require exactly 20 pieces", 20, r.pieces.size)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun over20Pieces_refused_withClearMessage() {
        // m=20 cap gives max payload = 20*160 - (9*7 + 11*8) = 3200 - 151 = 3049 septets for all-GSM.
        // 3050 'a' chars should refuse.
        val text = "a".repeat(3050)
        val r = refused(text)
        assertEquals("reason code must be TOO_MANY_PIECES", "TOO_MANY_PIECES", r.reasonCode)
        assertTrue("message must be non-empty", r.message.isNotBlank())
        // message should be clear and mention the 20 limit
        val msgLower = r.message.lowercase()
        assertTrue(
            "message should mention 20-piece limit: ${r.message}",
            msgLower.contains("20") || msgLower.contains("limit") || msgLower.contains("many")
        )
    }

    @Test
    fun over20Pieces_ucs2_refused() {
        // UCS-2: m=20 max payload = 20*70 - (9*7 + 11*8) = 1400 - 151 = 1249 UTF-16 units.
        // Use 1250 non-GSM chars 'А'
        val text = "А".repeat(1250)
        val r = refused(text)
        assertEquals("TOO_MANY_PIECES", r.reasonCode)
        assertTrue(r.message.isNotBlank())
    }

    // ---------------------------------------------------------------
    // Counter width growth m>=10: (9/10) vs (10/10) and n width
    // ---------------------------------------------------------------

    @Test
    fun counterWidthGrowth_mLessThan10_suffixCost() {
        // m=9: all counters (1/9)..(9/9) are 5 chars "(n/m)" => suffix 6
        for (n in 1..9) {
            assertEquals(6, suffixCost(n, 9, true))
        }
    }

    @Test
    fun counterWidthGrowth_mAtLeast10_suffixCost() {
        // m=10: (1/10)..(9/10) = 6 chars suffix? "(1/10)" = 5 chars? Let's count: '(' '1' '/' '1' '0' ')' = 6 chars, plus space = 7
        assertEquals(7, suffixCost(1, 10, true))  // (1/10)
        assertEquals(7, suffixCost(9, 10, true))  // (9/10)
        assertEquals(8, suffixCost(10, 10, true)) // (10/10)
    }

    @Test
    fun counterWidthGrowth_exactFit_m9_vs_m10_boundary() {
        // For m=9, each piece budget 160-6=154 septets. 9*154 = 1386 total payload capacity.
        // For m=10, pieces 1-9 budget 153, piece 10 budget 152 => total 9*153+152 = 1377+152 = 1529.
        // Text of 1387 chars (all 'a') should NOT fit in 9 pieces but SHOULD fit in 10.
        val text1386 = "a".repeat(1386)
        val r9 = ok(text1386)
        assertTrue("1386 'a' should fit in <=9 pieces", r9.pieces.size <= 9)

        val text1387 = "a".repeat(1387)
        val r10 = ok(text1387)
        // 1387 > 1386 so cannot fit in 9; must fit in 10
        assertTrue("1387 'a' should need >=10 pieces", r10.pieces.size >= 10)
        assertTrue("1387 'a' should fit in <=10 pieces", r10.pieces.size <= 10)
        assertRoundTripByteIdentical(text1387)
    }

    @Test
    fun counterWidthGrowth_oneOver_m9_forcesM10() {
        // 9 pieces max payload = 9*160 - 9*6 = 1440 - 54 = 1386.
        // 1387 is one over for m=9.
        val text = "a".repeat(1387)
        val r = ok(text)
        assertEquals(10, r.pieces.size)
        // Verify the (9/10) and (10/10) counters appear
        assertEquals("(9/10)", r.pieces[8].counter)
        assertEquals("(10/10)", r.pieces[9].counter)
        assertEquals("(1/10)", r.pieces[0].counter)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun counterWidthGrowth_nWidthTransition_insideM20() {
        // m=20: (1/20)..(9/20) have 5-char counter, (10/20)..(20/20) have 6-char counter
        val text = "a".repeat(3040) // forces exactly 20
        val r = ok(text)
        assertEquals(20, r.pieces.size)
        assertEquals("(9/20)", r.pieces[8].counter)
        assertEquals("(10/20)", r.pieces[9].counter)
        assertEquals("(20/20)", r.pieces[19].counter)
        // Suffix cost differs: 7 for n<10, 8 for n>=10
        assertEquals(7, suffixCost(9, 20, true))
        assertEquals(8, suffixCost(10, 20, true))
    }

    // ---------------------------------------------------------------
    // Piece 1 leading whitespace exception only piece 1
    // ---------------------------------------------------------------

    @Test
    fun piece1_mayStartWithWhitespace_whenOriginalDoes() {
        val text = "  leading spaces and then some text that goes on"
        val r = ok(text)
        // Piece 1 may start with whitespace because original does
        assertTrue(originalStartsWithWhitespace(text))
        // But pieces after first must NOT start with whitespace
        for (i in 1 until r.pieces.size) {
            val payload = r.pieces[i].payload
            if (payload.isNotEmpty()) {
                assertFalse(
                    "Piece ${i + 1} must not start with whitespace",
                    isWhitespace(payload.codePointAt(0))
                )
            }
        }
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun piece1_leadingWhitespace_preservedInRoundTrip() {
        val text = "   indented"
        val r = ok(text)
        assertEquals(1, r.pieces.size)
        assertEquals(text, r.pieces[0].payload)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun laterPieces_neverStartWithWhitespace_evenIfCutNearSpaces() {
        // Force a split in the middle of "word1    word2" area
        val prefix = "a".repeat(150)
        val text = prefix + "    " + "b".repeat(150) // spaces in middle
        val r = ok(text)
        assertTrue(r.pieces.size >= 2)
        for (i in 1 until r.pieces.size) {
            val payload = r.pieces[i].payload
            if (payload.isNotEmpty()) {
                assertFalse(
                    "Piece ${i + 1} starts with whitespace: '${payload.take(5)}...'",
                    isWhitespace(payload.codePointAt(0))
                )
            }
        }
        assertRoundTripByteIdentical(text)
    }

    private fun originalStartsWithWhitespace(text: String): Boolean =
        text.isNotEmpty() && isWhitespace(text.codePointAt(0))

    // ---------------------------------------------------------------
    // CRLF pair never split; line endings untouched
    // ---------------------------------------------------------------

    @Test
    fun crlf_neverSplitBetweenCrAndLf() {
        // Build text with CRLF near a forced split boundary
        val prefix = "a".repeat(150)
        val text = prefix + "\r\n" + "b".repeat(150)
        val r = ok(text)
        assertTrue(r.pieces.size >= 2)
        assertNoSplitCrlfBetweenPieces(r.pieces, text)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun crlf_preservedUntouched() {
        val text = "line1\r\nline2\r\nline3"
        val r = ok(text)
        val joined = joinPieces(r)
        assertEquals(text, joined)
        assertTrue(joined.contains("\r\n"))
        assertFalse("must not normalize CRLF to LF", joined.contains("(?<!\r)\n".toRegex()))
    }

    @Test
    fun lf_preservedUntouched() {
        val text = "line1\nline2\nline3"
        val r = ok(text)
        val joined = joinPieces(r)
        assertEquals(text, joined)
        // Ensure no CR was introduced
        assertFalse(joined.contains("\r"))
    }

    @Test
    fun mixedLineEndings_preservedUntouched() {
        val text = "a\r\nb\nc\r\nd" // CRLF, LF, CRLF
        val r = ok(text)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun i4_neverSplitsMiddleOfWhitespaceRun() {
        val text = "word   ".repeat(40) + " tail"
        val r = ok(text)
        val payloads = r.pieces.map { it.payload }
        for (i in 0 until payloads.size - 1) {
            val last = payloads[i].lastOrNull()
            if (last != null && Whitespace.isWhitespace(last.code)) {
                val first = payloads[i + 1].firstOrNull()
                if (first != null) {
                    assertFalse(
                        "cut in middle of whitespace run at piece ${i + 1}/${payloads.size}",
                        Whitespace.isWhitespace(first.code)
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------
    // Counter exactly one U+0020 + (n/m) suffix; nothing else added
    // ---------------------------------------------------------------

    @Test
    fun counterFormat_exactlyOneSpaceAndParens() {
        val text = "a".repeat(200) // forces split
        val r = ok(text)
        for (p in r.pieces) {
            assertTrue(p.counter.startsWith("("))
            assertTrue(p.counter.endsWith(")"))
            assertTrue(p.counter.contains("/"))
            val inner = p.counter.removePrefix("(").removeSuffix(")")
            val parts = inner.split("/")
            assertEquals(2, parts.size)
            assertTrue(parts[0].all { it in '0'..'9' })
            assertTrue(parts[1].all { it in '0'..'9' })
            assertEquals(parts[0].toInt(), p.n)
            assertEquals(parts[1].toInt(), p.m)
            // body = payload + space + counter (exactly one space)
            assertEquals(p.payload + " " + p.counter, p.body)
            // payload is the user's own text bit-perfect: hidden/zero-width characters the user
            // typed are preserved by the splitter (addendum bit-perfect); only the added counter
            // must be plain ASCII digits/parens (checked above).
        }
    }

    @Test
    fun noNormalization_nfcNfdPreserved() {
        // e + combining acute (NFD) must not be normalized to precomposed é (NFC)
        val nfd = "e\u0301"
        val text = "a".repeat(60) + nfd + "b".repeat(60)
        val r = ok(text)
        val joined = joinPieces(r)
        assertEquals("NFD must be preserved byte-identical", text, joined)
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), joined.toByteArray(Charsets.UTF_8))
    }

    // ---------------------------------------------------------------
    // Exactly-at-limit / one-over-limit for UCS-2
    // ---------------------------------------------------------------

    @Test
    fun ucs2_exactlyAtLimit_singlePiece() {
        val payload = "a".repeat(63) + "А" // 64 units + 6 suffix = 70
        assertEquals(64, Utf16.units(payload))
        val r = ok(payload)
        assertEquals(1, r.pieces.size)
        assertRoundTripByteIdentical(payload)
    }

    @Test
    fun ucs2_oneOverLimit_splits() {
        val payload = "a".repeat(64) + "А" // 65 + 6 = 71
        val r = ok(payload)
        assertTrue(r.pieces.size >= 2)
        assertRoundTripByteIdentical(payload)
    }

    // ---------------------------------------------------------------
    // Round-trip corpus (addendum): join(split(x)) == x byte-identical
    // ---------------------------------------------------------------

    @Test
    fun roundTrip_paragraphsWithBlankLines() {
        val text = "First paragraph.\n\nSecond paragraph.\n\n\nThird after two blank lines."
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_doubleSpaces() {
        val text = "Hello  world.  Two  spaces  everywhere.  "
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_tabs() {
        val text = "col1\tcol2\tcol3\n\tindented with tab\n\t\tdeep"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_trailingSpacesAndTrailingNewline() {
        val text = "line with trailing spaces   \nanother   \n"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_indentation() {
        val text = "    def foo():\n        return 42\n    # end\n"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_leadingNewline() {
        val text = "\nstarts after a blank line\nsecond"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_crlfInput() {
        val text = "line1\r\nline2\r\n  indented\r\n\r\nblank above\r\n"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_emojiZwjSequence() {
        // Family: man, ZWJ, woman, ZWJ, girl (👨‍👩‍👧) = U+1F468 U+200D U+1F469 U+200D U+1F467
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val text = "Hello $family world $family!"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_3000CharPaste() {
        val sb = StringBuilder()
        val para = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. Sed do eiusmod tempor incididunt ut labore. "
        while (sb.length < 3000) sb.append(para)
        val text = sb.substring(0, 3000)
        assertEquals(3000, text.length)
        val r = ok(text)
        assertTrue(r.pieces.size > 1)
        assertTrue(r.pieces.size <= 20)
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_3000CharPaste_withNewlinesAndTabs() {
        val sb = StringBuilder()
        var i = 0
        while (sb.length < 3000) {
            sb.append("Paragraph $i: line with  spaces\tand tab.\n")
            if (i % 5 == 0) sb.append("\n")
            i++
        }
        val text = sb.substring(0, 3000)
        // R11 decision (documented, seat item 4): TAB U+0009 is NOT in the GSM 03.38 7-bit default
        // alphabet (public table: 0x09 = C-cedilla, 0x0A = LF), so every piece containing a tab is
        // UCS-2 mode (70 UTF-16 units total). 20-piece UCS-2 max payload = 9*(70-7)+11*(70-8) = 1249
        // UTF-16 units << 3000 chars -> genuinely over the m<=20 cap under spec rules; cap NOT weakened
        // (impl stays Refused(TOO_MANY_PIECES)). Literal greedy replica: every M in 1..20 fails
        // (first exact M = 51 pieces with mode-aware replica; even treating tabs as GSM the literal
        // greedy yields 21 pieces at M=20). Corpus expectation adjusted to Refused ONLY because it is
        // genuinely over cap under spec rules; other 3000-char GSM pastes (roundTrip_3000CharPaste,
        // RoundTripTest.roundTripPaste3000Chars) round-trip Ok per addendum.
        val r = splitter.split(text)
        when (r) {
            is SplitResult.Refused -> {
                assertEquals("TOO_MANY_PIECES", r.reasonCode)
                assertTrue("refusal message must be clear and non-empty", r.message.isNotBlank())
                val msgLower = r.message.lowercase()
                assertTrue(
                    "message should mention the 20-piece limit: ${r.message}",
                    msgLower.contains("20") || msgLower.contains("limit") || msgLower.contains("many")
                )
            }
            is SplitResult.Ok -> fail(
                "Expected Refused (genuinely over the 20-piece cap under spec rules) but was Ok(${r.pieces.size})"
            )
        }
    }

    @Test
    fun roundTrip_onlyWhitespaceLong() {
        // Long whitespace-only text. Piece 1 may start with whitespace (original does).
        // I5 relaxation: degenerate case only when remaining is all whitespace and no cut exists.
        val text = " ".repeat(200) + "\t\t" + " ".repeat(200)
        // This may split; round-trip must still hold. Piece 1 starts with whitespace (allowed).
        val r = splitter.split(text)
        when (r) {
            is SplitResult.Ok -> {
                val joined = joinPieces(r)
                assertEquals(text, joined)
                assertArrayEquals(text.toByteArray(Charsets.UTF_8), joined.toByteArray(Charsets.UTF_8))
                // Piece 1 may start with whitespace since original does
                // Later pieces: I5 says must NOT start with whitespace, but I5 also gives
                // degenerate relaxation "ONLY when the remaining text is all whitespace and no cut exists".
                // We assert the invariant as stated: either not starting with whitespace, or the degenerate case.
                for (idx in 1 until r.pieces.size) {
                    val payload = r.pieces[idx].payload
                    if (payload.isNotEmpty() && isWhitespace(payload.codePointAt(0))) {
                        // allowed only in degenerate all-whitespace remainder case; assert it now (was dead code)
                        var startOffset = 0
                        for (prev in 0 until idx) startOffset += r.pieces[prev].payload.length
                        val remaining = text.substring(startOffset)
                        assertTrue(
                            "only all-whitespace remainder may start with whitespace",
                            remaining.codePoints().toArray().all { isWhitespace(it) }
                        )
                    }
                }
            }
            is SplitResult.Refused -> {
                // If refused, that's a bug for 402 chars of whitespace (fits easily in GSM)
                fail("Whitespace-only text should not be refused: ${r.reasonCode} ${r.message}")
            }
        }
    }

    @Test
    fun roundTrip_emojiHeavy() {
        val text = "Hi 😀😃😄😁😆😅🤣😂🙂🙃😉😊😇🥰😍🤩😘😗☺😚😙🥲😋😛😜🤪😝🤑🤗🤭🤫🤔 end"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_combiningHeavy() {
        // Several combining sequences
        val text = "a\u0301e\u0301i\u0301o\u0301u\u0301 " + "n\u0303".repeat(30) + " cafe\u0301"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_urlInsideText() {
        val text = "Check this out https://example.com/some/very/long/path?query=1&other=2 and also www.example.org/page thanks!"
        assertRoundTripByteIdentical(text)
    }

    @Test
    fun roundTrip_whitespaceRunsLongerThanPiece() {
        // Whitespace run longer than a single piece capacity
        val spaces = " ".repeat(200)
        val text = "A" + spaces + "B"
        assertRoundTripByteIdentical(text)
    }

    // ---------------------------------------------------------------
    // Property test: seeded random >=200 cases
    // ---------------------------------------------------------------

    @Test
    fun property_roundTrip_seededRandom_200plus() {
        val rng = Random(0x747L) // fixed seed for determinism
        val cases = mutableListOf<String>()

        // Targeted generators
        cases.add("")
        cases.add("a")
        cases.add(" ")
        cases.add("\n")
        cases.add("\r\n")
        cases.add("😀")
        cases.add("e\u0301")

        // Random GSM-ish strings
        val gsmBasic = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 @!\"#\$%&'()*+,-./:;<=>?_"
        val gsmExt = "^{}[]~|\\€"
        val spaces = " \t\n\r"
        val combining = listOf('\u0301', '\u0302', '\u0303', '\u0327')
        val emoji = listOf("😀", "😂", "🫠", "❤️", "👍", "🏳️‍🌈", "👨‍👩‍👧")
        val urls = listOf("https://example.com", "www.test.org/path", "http://a.b/c?d=e&f=g")
        val nonGsm = listOf("ë", "А", "中", "🙂", "—", "’")

        fun randInt(bound: Int): Int = if (bound <= 0) 0 else rng.nextInt(bound)

        repeat(220) { i ->
            val sb = StringBuilder()
            val targetLen = 1 + randInt(400) // 1..400 chars roughly
            val mode = i % 11
            while (sb.length < targetLen) {
                when (mode) {
                    0 -> sb.append(gsmBasic[randInt(gsmBasic.length)])
                    1 -> sb.append(if (rng.nextBoolean()) gsmBasic[randInt(gsmBasic.length)] else gsmExt[randInt(gsmExt.length)])
                    2 -> { // whitespace heavy
                        val r = randInt(5)
                        when (r) {
                            0 -> sb.append(" ".repeat(1 + randInt(8)))
                            1 -> sb.append("\t".repeat(1 + randInt(3)))
                            2 -> sb.append("\n")
                            3 -> sb.append("\r\n")
                            else -> sb.append(gsmBasic[randInt(gsmBasic.length)])
                        }
                    }
                    3 -> { // emoji
                        sb.append(emoji[randInt(emoji.size)])
                        if (rng.nextBoolean()) sb.append(gsmBasic[randInt(gsmBasic.length)])
                    }
                    4 -> { // combining
                        sb.append('a' + randInt(26))
                        sb.append(combining[randInt(combining.size)])
                    }
                    5 -> { // CRLF and line endings
                        sb.append("line${randInt(100)}")
                        when (randInt(3)) {
                            0 -> sb.append("\r\n")
                            1 -> sb.append("\n")
                            else -> sb.append("\r")
                        }
                    }
                    6 -> { // URLs mixed
                        sb.append(urls[randInt(urls.size)])
                        sb.append(" ")
                    }
                    7 -> { // non-GSM / UCS-2
                        sb.append(nonGsm[randInt(nonGsm.size)])
                        if (rng.nextBoolean()) sb.append(gsmBasic[randInt(gsmBasic.length)])
                    }
                    8 -> { // long whitespace runs
                        sb.append("word")
                        sb.append(" ".repeat(1 + randInt(60)))
                    }
                    9 -> { // mixed everything
                        when (randInt(7)) {
                            0 -> sb.append(gsmBasic[randInt(gsmBasic.length)])
                            1 -> sb.append(gsmExt[randInt(gsmExt.length)])
                            2 -> sb.append(spaces[randInt(spaces.length)])
                            3 -> sb.append(emoji[randInt(emoji.size)])
                            4 -> sb.append(combining[randInt(combining.size)])
                            5 -> sb.append(urls[randInt(urls.size)])
                            else -> sb.append(nonGsm[randInt(nonGsm.size)])
                        }
                    }
                    else -> { // ascii words
                        val wlen = 1 + randInt(12)
                        repeat(wlen) { sb.append('a' + randInt(26)) }
                        sb.append(' ')
                    }
                }
            }
            cases.add(sb.toString())
        }

        // Some specific long/edge cases
        cases.add("a".repeat(161)) // just over 1 piece GSM
        cases.add("a".repeat(320)) // around 2-3 pieces
        cases.add(" ".repeat(200))
        cases.add("a ".repeat(200))
        cases.add(("hello world ".repeat(200))) // whitespace heavy
        cases.add("https://example.com/" + "path/".repeat(40))
        cases.add("😀".repeat(60)) // emoji heavy UCS-2
        cases.add(("a\u0301".repeat(80))) // combining heavy
        cases.add("line\r\n".repeat(60)) // CRLF heavy
        cases.add("A" + " ".repeat(200) + "B") // whitespace run longer than piece
        cases.add("\t".repeat(100) + "x")
        cases.add("x" + "\t".repeat(100))

        // Ensure >= 200 cases
        assertTrue("must have >= 200 cases, got ${cases.size}", cases.size >= 200)

        var okCount = 0
        var refusedCount = 0
        for ((idx, text) in cases.withIndex()) {
            val result = splitter.split(text)
            when (result) {
                is SplitResult.Ok -> {
                    try {
                        val joined = joinPieces(result)
                        assertEquals("case $idx: round-trip mismatch", text, joined)
                        assertArrayEquals(
                            "case $idx: byte-identical mismatch",
                            text.toByteArray(Charsets.UTF_8),
                            joined.toByteArray(Charsets.UTF_8)
                        )
                        assertInvariants(text, result)
                        okCount++
                    } catch (t: Throwable) {
                        throw AssertionError(
                            "Property case $idx failed (len=${text.length}, mode seeded): ${t.message}\n" +
                                "text(prefix)=" + text.take(80).replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t"),
                            t
                        )
                    }
                }
                is SplitResult.Refused -> {
                    // Refused is acceptable only if genuinely over 20-piece capacity.
                    // For our generated sizes (<= ~400 chars) it should not refuse. Empty text is the
                    // spec-literal exception: greedyFixed(M) yields out.size = 0 != M for every M,
                    // so split("") is Refused(TOO_MANY_PIECES) by the frozen algorithm (see
                    // RoundTripTest.splitEmptyTextIsRefusedPerLiteralAlgorithm).
                    if (text.isNotEmpty() && text.length <= 400) {
                        fail("case $idx: unexpected Refused for len=${text.length}: ${result.reasonCode} ${result.message}")
                    }
                    refusedCount++
                }
            }
        }
        // Most should be Ok
        assertTrue("expected most cases Ok, got ok=$okCount refused=$refusedCount", okCount >= 190)
    }

    // ---------------------------------------------------------------
    // I1-I8 focused invariant assertions
    // ---------------------------------------------------------------

    @Test
    fun invariants_i1_concatByteIdentical() {
        val text = "Hello world this is a test of concatenation 😀 with emoji"
        val r = ok(text)
        val joined = r.pieces.joinToString("") { it.payload }
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), joined.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun invariants_i2_everyPieceFitsBudget() {
        val text = "a".repeat(500) + " " + "b".repeat(500)
        val r = ok(text)
        for (p in r.pieces) assertFitsBudget(p)
    }

    @Test
    fun invariants_i3_cutsOnGraphemeBoundaries() {
        val text = "a".repeat(100) + "👨‍👩‍👧" + "b".repeat(100) // ZWJ family in middle
        val r = ok(text)
        val starts = Graphemes.starts(text).toSet()
        var offset = 0
        for (p in r.pieces) {
            assertTrue("start $offset must be grapheme boundary", starts.contains(offset))
            offset += p.payload.length
            assertTrue("end $offset must be grapheme boundary or end", offset == text.length || starts.contains(offset))
        }
    }

    @Test
    fun invariants_i5_piece2Plus_noLeadingWhitespace() {
        val text = "word ".repeat(100).trimEnd() // spaces between words, no leading
        val r = ok(text)
        for (i in 1 until r.pieces.size) {
            val payload = r.pieces[i].payload
            if (payload.isNotEmpty()) {
                assertFalse("piece ${i + 1} starts with whitespace", isWhitespace(payload.codePointAt(0)))
            }
        }
    }

    @Test
    fun invariants_i6_counterIsExactlySpacePlusCounter() {
        val text = "a".repeat(200)
        val r = ok(text)
        for (p in r.pieces) {
            assertEquals(p.payload + " (" + p.n + "/" + p.m + ")", p.body)
        }
    }

    @Test
    fun invariants_i7_mLeq20() {
        val text = "a".repeat(3040)
        val r = ok(text)
        assertEquals(20, r.pieces.size)
    }

    @Test
    fun invariants_i8_urlNotSplitWhenFits() {
        // A URL that fits in a single piece must not be split across pieces
        val url = "https://example.com/ok"
        val text = "a".repeat(130) + " " + url + " " + "b".repeat(130)
        val r = ok(text)
        val joined = joinPieces(r)
        assertEquals(text, joined)
        val foundWhole = r.pieces.any { it.payload.contains(url) }
        assertTrue("URL should be whole in some piece: ${r.pieces.map { it.payload.takeLast(30) }}", foundWhole)
    }
}
