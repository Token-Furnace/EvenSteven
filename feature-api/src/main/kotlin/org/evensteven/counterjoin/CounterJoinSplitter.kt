package org.evensteven.counterjoin

/**
 * A single payload piece of a counter-joined split.
 *
 * Spec: COUNTER-JOIN-spec.md lines 7-13, addendum 26-33 (bit-perfect).
 * - [counter] is plain ASCII "(n/m)" with no extra characters.
 * - [body] is payload + exactly one U+0020 + counter (spec lines 9, 26-28).
 *   Nothing else is added; no normalization is applied.
 */
data class Piece(val payload: String, val n: Int, val m: Int) {
    /** Counter suffix "(n/m)" (plain ASCII digits). Spec lines 9, 13. */
    val counter: String get() = "($n/$m)"

    /**
     * On-the-wire piece body: payload + " " + counter.
     * Exactly one U+0020 separates payload and counter (spec lines 9, 26-28).
     * For m = 1 the caller sends the text itself, without this counter.
     */
    val body: String get() = payload + " " + counter
}

/**
 * Result of [CounterJoinSplitter.split].
 *
 * Spec lines 10-12.
 */
sealed interface SplitResult {
    /** Successful split into [pieces] in order, counters (i/m) i=1..m. */
    data class Ok(val pieces: List<Piece>) : SplitResult

    /**
     * Text cannot be split within the 20-piece cap while satisfying all rules.
     * [reasonCode] is stable for programmatic checks; [message] is clear English.
     * Spec line 11.
     */
    data class Refused(val reasonCode: String, val message: String) : SplitResult
}

/**
 * Deterministic counter-join splitter for SMS composition.
 *
 * Algorithm (spec lines 7-13, addendum 26-33; SHARED-SPLIT-ALGO.md authoritative):
 * - Try M = 1..20 ascending (greedyFixed). Return the first M that yields exactly M
 *   pieces all fitting with all rules satisfied. Otherwise Refused("TOO_MANY_PIECES", ...)
 *   naming the 20-piece limit (spec line 11).
 * - Per-piece encoding (spec lines 7-8, 12): a piece is GSM-7 mode iff every code point
 *   of its payload is GSM-7 encodable (counter is ASCII, always GSM-7). GSM mode budget
 *   is 160 septets total for payload+counter; UCS-2 mode budget is 70 UTF-16 code units
 *   total for payload+counter.
 * - suffixCost(n,1) = 0 (no counter is sent); otherwise 4 + digits(n) + digits(m) (space + '(' + '/' + ')' + digits),
 *   counted in septets for GSM mode / UTF-16 units for UCS-2 mode (spec line 13).
 * - Cuts prefer whitespace-run ends inside last-20-units window scanning downward from
 *   the max fitting end; never split inside a URL that fits whole in the piece; fallback
 *   to inside-word cut. Invariants I1-I8 hold (spec addendum 26-33).
 *
 * Consumes helpers (exact frozen signatures, package org.evensteven.counterjoin):
 * [Gsm7.isGsm7Encodable], [Gsm7.septetCost], [Gsm7.septets], [Utf16.units],
 * [Graphemes.starts], [Whitespace.isWhitespace].
 *
 * Zero Android/engine imports.
 */
class CounterJoinSplitter {

    /**
     * Split [text] into counter-joined SMS pieces.
     *
     * @return [SplitResult.Ok] with pieces whose payloads concatenate byte-identically to
     *   [text] and whose bodies fit their per-piece budgets, or [SplitResult.Refused] with
     *   reasonCode "TOO_MANY_PIECES" when no M in 1..20 satisfies the rules.
     *
     * Spec lines 7-13, 26-33. Invariants I1-I8.
     */
    fun split(text: String): SplitResult {
        val gStarts = Graphemes.starts(text)
        // Grapheme boundaries are starts union {text.length}, in ascending order.
        val boundaries = graphemeBoundaries(text, gStarts)
        for (m in 1..MAX_PIECES) {
            val pieces = greedyFixed(text, boundaries, m)
            if (pieces != null && pieces.size == m) {
                return SplitResult.Ok(pieces)
            }
        }
        return SplitResult.Refused(
            reasonCode = "TOO_MANY_PIECES",
            message = "Text cannot be split into at most $MAX_PIECES SMS pieces while " +
                "preserving content and counter-join split rules (20-piece limit)."
        )
    }

    /**
     * Greedy fixed-M split (spec algorithm).
     *
     * @return list of exactly [m] pieces if successful, or null if text does not fit in [m]
     *   pieces under the rules.
     */
    private fun greedyFixed(text: String, boundaries: IntArray, m: Int): List<Piece>? {
        val out = ArrayList<Piece>(m)
        var s = 0 // code-unit offset (grapheme boundary)
        var i = 1
        val len = text.length
        while (s < len) {
            if (i > m) return null // would need more than m pieces
            val suffix = suffixCost(i, m)
            val eMax = maxFittingEnd(text, boundaries, s, suffix)
                ?: return null // cannot fit even one grapheme
            
            // FIX: If the entire remaining text fits in this piece, cut at text.length
            // directly without re-applying chooseCut. This prevents over-splitting.
            // The whole remainder (s..len) with suffix fits exactly in the piece budget.
            // No whitespace/URL preference needed since there's no next piece (I5 moot).
            // Trailing whitespace is protected by counter per spec.
            if (eMax == len && fits(text, s, len, suffix)) {
                out.add(Piece(text.substring(s), i, m))
                s = len
                i++
                continue
            }
            
            val cut = chooseCut(text, boundaries, s, eMax, i)
            if (cut <= s || cut > eMax) return null // safety: must advance within fit
            // I3: cut is a grapheme boundary (chooseCut only returns boundaries).
            // I6: payload is exact substring, no normalization.
            out.add(Piece(text.substring(s, cut), i, m))
            s = cut
            i++
            if (i > m && s < len) return null
        }
        // Must produce exactly m pieces (spec: "exactly-M success").
        if (out.size != m) return null
        // I1/I5/I7 sanity (structural): payloads concat to original by construction;
        // caller/property tests assert I1-I8.
        return out
    }

    /**
     * Largest grapheme end e (e in boundaries, e > s) such that payload s..e fits with [suffix].
     *
     * Spec: "largest grapheme end e (e in G, e>s) such that piece(s..e) fits".
     */
    private fun maxFittingEnd(text: String, boundaries: IntArray, s: Int, suffix: Int): Int? {
        var best: Int? = null
        // boundaries are ascending; scan forward but keep largest fitting.
        // (Linear scan is fine for SMS-sized text; could binary search.)
        for (b in boundaries) {
            if (b <= s) continue
            if (fits(text, s, b, suffix)) {
                best = b
            } else {
                // Costs grow monotonically as the payload extends (more chars => >= cost)
                // and mode can only flip GSM->UCS2 (never back). After flip, UCS-2 budget
                // (70 units) is the binding constraint; adding more chars keeps it non-fitting.
                // Breaking is safe and avoids scanning the whole tail.
                break
            }
        }
        return best
    }

    /**
     * Whether payload text[s until e] + suffix fits its per-piece budget.
     *
     * GSM mode if every code point of payload is GSM-7 encodable: 160 septets total.
     * Otherwise UCS-2 mode: 70 UTF-16 code units total. Spec lines 7-8, 12.
     */
    private fun fits(text: String, s: Int, e: Int, suffix: Int): Boolean {
        val payload = text.substring(s, e)
        val gsmSeptets = Gsm7.septets(payload)
        return if (gsmSeptets != null) {
            gsmSeptets + suffix <= GSM_BUDGET
        } else {
            Utf16.units(payload) + suffix <= UCS2_BUDGET
        }
    }

    /**
     * Choose cut point p (grapheme boundary, s < p <= eMax) per spec.
     *
     * Preference (spec addendum 29, 33): whitespace-run-end inside last-20-units window,
     * scanning downward from eMax. A cut is accepted only if:
     *  (a) cp at p-1 is whitespace AND (p == text.length || cp at p is NOT whitespace)
     *      (directly AFTER a whitespace run, run maximal), and
     *  (b) not splitting inside a URL that fits whole in this piece.
     *
     * Fallback: largest grapheme boundary p <= eMax with s < p and
     * (p == text.length || !Whitespace.isWhitespace(cp at p)) and same URL guard.
     * If still none, p = eMax (degenerate; I5 relaxed only when remaining text is all
     * whitespace and no cut exists) (spec line 29 note).
     */
    private fun chooseCut(text: String, boundaries: IntArray, s: Int, eMax: Int, pieceIndex: Int): Int {
        val windowCandidates = windowBoundaries(text, boundaries, s, eMax)
        val urlSpans = urlSpans(text)

        // Preferred: whitespace-run-end inside last-20-units window, scan downward from eMax.
        for (k in windowCandidates.indices.reversed()) {
            val p = windowCandidates[k]
            if (p <= s || p > eMax) continue
            if (isWhitespaceRunEnd(text, p) && !splitsWholeUrlInsidePiece(urlSpans, s, eMax, p)) {
                // I5: payload of piece i>=2 must NOT start with whitespace.
                // A whitespace-run-end cut means p is after whitespace; the next piece would
                // start at p which is non-whitespace (by run-end definition) or end-of-text.
                // So this is safe for I5. Also I4 satisfied.
                return p
            }
        }

        // Fallback: largest grapheme boundary p <= eMax with s < p and
        // (p == text.length || !Whitespace.isWhitespace(cp at p)) and same URL guard.
        // (Spec addendum 29.) I5: next piece starts at p, which is non-whitespace here
        // (or end-of-text), so piece i>=2 cannot start with whitespace.
        val allCandidatesDesc = boundaries.filter { it > s && it <= eMax }.sortedDescending()
        for (p in allCandidatesDesc) {
            if (isNonWhitespaceStartOrEnd(text, p) && !splitsWholeUrlInsidePiece(urlSpans, s, eMax, p)) {
                return p
            }
        }

        // Least-violation fallback (R11, documented spec conflict): when no rule-satisfying cut
        // exists, prefer a cut BEFORE a whitespace-run start (piece ends before the run; the next
        // piece unavoidably leads with whitespace, violating I5) over a mid-run degenerate cut
        // (which violates I4 AND I5). I4 stays "never mid-run" unless unavoidable all-whitespace.
        // Largest such p (closest to eMax) first; URL guard applies the same.
        val runStartDesc = boundaries.filter { it > s && it <= eMax }.sortedDescending()
        for (p in runStartDesc) {
            if (isBeforeWhitespaceRunStart(text, p) && !splitsWholeUrlInsidePiece(urlSpans, s, eMax, p)) {
                return p
            }
        }

        // Degenerate: no rule-satisfying cut found. Use eMax.
        // Spec: "if still none, p = e_max (degenerate; then I5 may be relaxed ONLY when the
        // remaining text is all whitespace and no cut exists)".
        return eMax
    }

    // ---------------------------------------------------------------------
    // Grapheme boundaries
    // ---------------------------------------------------------------------

    /**
     * Returns sorted distinct grapheme boundary offsets: all starts plus text.length.
     * I3: cuts must land on these boundaries (never inside surrogate pair, combining
     * sequence, ZWJ emoji sequence, or CR/LF pair).
     */
    private fun graphemeBoundaries(text: String, starts: List<Int>): IntArray {
        // Ensure 0 and text.length are present; starts should already include 0.
        val set = LinkedHashSet<Int>(starts.size + 2)
        for (s in starts) {
            if (s >= 0 && s <= text.length) set.add(s)
        }
        set.add(0)
        set.add(text.length)
        val arr = set.toIntArray()
        arr.sort()
        // Deduplicate (shouldn't be needed but defensive).
        if (arr.isEmpty()) return intArrayOf(0)
        var w = 1
        for (r in 1 until arr.size) {
            if (arr[r] != arr[r - 1]) {
                arr[w++] = arr[r]
            }
        }
        return arr.copyOf(w)
    }

    // ---------------------------------------------------------------------
    // Window (last 20 units of piece mode)
    // ---------------------------------------------------------------------

    /**
     * Grapheme boundaries p (s < p <= eMax) such that the unit distance from p to eMax
     * is <= 20 units of the piece mode at eMax.
     *
     * "Approximate by piece mode at e_max" (spec). Mode is GSM if payload s..eMax is
     * all GSM-7 encodable, else UCS-2.
     */
    private fun windowBoundaries(text: String, boundaries: IntArray, s: Int, eMax: Int): IntArray {
        val payloadModeGsm = Gsm7.isGsm7Encodable(text.substring(s, eMax))
        val result = ArrayList<Int>()
        for (p in boundaries) {
            if (p <= s || p > eMax) continue
            val dist = unitDistance(text, p, eMax, payloadModeGsm)
            if (dist <= WINDOW_UNITS) {
                result.add(p)
            }
        }
        // Ensure eMax itself is considered (distance 0).
        if (result.isEmpty() || result.last() != eMax) {
            // eMax is a boundary by construction; include if not present.
            if (eMax > s) {
                val idx = result.binarySearch(eMax)
                if (idx < 0) result.add(-idx - 1, eMax)
            }
        }
        return result.toIntArray()
    }

    /**
     * Unit distance between code-unit offsets [from] and [to] (from <= to) in the given mode.
     * GSM mode: septet count of text[from until to]. UCS-2 mode: UTF-16 code units (to-from).
     */
    private fun unitDistance(text: String, from: Int, to: Int, gsmMode: Boolean): Int {
        if (from >= to) return 0
        val seg = text.substring(from, to)
        return if (gsmMode) {
            Gsm7.septets(seg) ?: Utf16.units(seg) // fallback if segment not encodable (shouldn't happen)
        } else {
            Utf16.units(seg)
        }
    }

    // ---------------------------------------------------------------------
    // Whitespace / run-end checks (I4, I5)
    // ---------------------------------------------------------------------

    /**
     * True if p is directly AFTER a whitespace run and at a run end:
     * cp at p-1 is whitespace AND (p == text.length || cp at p is NOT whitespace).
     *
     * I4: a cut p with cp(p-1) whitespace must have cp(p) non-whitespace (run end)
     * unless p == text.length. Spec addendum 29.
     */
    private fun isWhitespaceRunEnd(text: String, p: Int): Boolean {
        if (p <= 0 || p > text.length) return false
        val cpBefore = codePointBefore(text, p) ?: return false
        if (!Whitespace.isWhitespace(cpBefore)) return false
        if (p == text.length) return true // end of text is a run end
        val cpAt = codePointAt(text, p) ?: return false
        return !Whitespace.isWhitespace(cpAt)
    }

    /**
     * True if p is end-of-text or the code point at p is NOT whitespace.
     * Used for fallback cut selection (spec: "largest grapheme boundary p <= e_max with
     * s < p and (p == text.length || !Whitespace.isWhitespace(cp at p)) ...").
     */
    private fun isNonWhitespaceStartOrEnd(text: String, p: Int): Boolean {
        if (p == text.length) return true
        val cpAt = codePointAt(text, p) ?: return true
        return !Whitespace.isWhitespace(cpAt)
    }

    /**
     * True if p is exactly BEFORE a whitespace run start: cp at p-1 is NOT whitespace and
     * cp at p IS whitespace (p < text.length). Cutting here ends the piece before the run;
     * the next piece unavoidably leads with whitespace (I5 violation, least-violation choice).
     */
    private fun isBeforeWhitespaceRunStart(text: String, p: Int): Boolean {
        if (p <= 0 || p >= text.length) return false
        val cpBefore = codePointBefore(text, p) ?: return false
        if (Whitespace.isWhitespace(cpBefore)) return false
        val cpAt = codePointAt(text, p) ?: return false
        return Whitespace.isWhitespace(cpAt)
    }

    private fun startsWithWhitespace(text: String, index: Int): Boolean {
        if (index >= text.length) return false
        val cp = codePointAt(text, index) ?: return false
        return Whitespace.isWhitespace(cp)
    }

    /** Code point starting at code-unit offset [index], or null if out of range. */
    private fun codePointAt(text: String, index: Int): Int? {
        if (index < 0 || index >= text.length) return null
        val c = text[index]
        if (c.isHighSurrogate() && index + 1 < text.length) {
            val lo = text[index + 1]
            if (lo.isLowSurrogate()) {
                return Character.toCodePoint(c, lo)
            }
        }
        if (c.isLowSurrogate()) {
            // Orphan low surrogate - treat as the char value; shouldn't occur on grapheme boundary.
            return c.code
        }
        return c.code
    }

    /** Code point ending at code-unit offset [index] (i.e. the cp whose last unit is index-1). */
    private fun codePointBefore(text: String, index: Int): Int? {
        if (index <= 0 || index > text.length) return null
        val c = text[index - 1]
        if (c.isLowSurrogate() && index - 2 >= 0) {
            val hi = text[index - 2]
            if (hi.isHighSurrogate()) {
                return Character.toCodePoint(hi, c)
            }
        }
        return c.code
    }

    // ---------------------------------------------------------------------
    // URL guard (I8)
    // ---------------------------------------------------------------------

    /**
     * A URL span [start, end) in code-unit offsets.
     *
     * URL token definition (spec / SHARED doc, documented here as required):
     * - scheme URL: [A-Za-z0-9+.\-]{1,}://[!-~]+
     * - www URL: www\.[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(/[!-~]*)?
     *
     * "Never split inside a URL that fits whole in the piece" (rule b / I8).
     */
    private data class UrlSpan(val start: Int, val end: Int)

    private fun urlSpans(text: String): List<UrlSpan> {
        if (text.isEmpty()) return emptyList()
        val spans = ArrayList<UrlSpan>()
        // Scheme URLs: [A-Za-z0-9+.\-]{1,}://[!-~]+
        val schemeRegex = Regex("[A-Za-z0-9+.\\-]+://[!-~]+")
        for (m in schemeRegex.findAll(text)) {
            spans.add(UrlSpan(m.range.first, m.range.last + 1))
        }
        // www URLs: www\.[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(/[!-~]*)?
        val wwwRegex = Regex("www\\.[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/[!-~]*)?")
        for (m in wwwRegex.findAll(text)) {
            val span = UrlSpan(m.range.first, m.range.last + 1)
            if (!spans.any { overlaps(it, span) }) {
                spans.add(span)
            }
        }
        spans.sortBy { it.start }
        return spans
    }

    private fun overlaps(a: UrlSpan, b: UrlSpan): Boolean = a.start < b.end && b.start < a.end

    /**
     * Rule (b) / I8: do not split inside a URL that fits whole in this piece.
     *
     * Returns true if cutting at [p] would split inside a URL span (start < p < end)
     * AND that whole URL fits inside the piece capacity [s]..[eMax].
     */
    private fun splitsWholeUrlInsidePiece(urlSpans: List<UrlSpan>, s: Int, eMax: Int, p: Int): Boolean {
        for (u in urlSpans) {
            if (u.start < p && p < u.end) {
                // p is inside this URL. Disallow only if the whole URL fits in s..eMax.
                if (u.start >= s && u.end <= eMax) {
                    return true
                }
                // If the URL does not fit whole in the piece, splitting inside it is allowed
                // as a last resort (the guard only protects URLs that fit whole).
            }
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Suffix / cost helpers
    // ---------------------------------------------------------------------

    /**
     * suffixCost(n,m) = 4 + digits(n) + digits(m); 0 for m = 1, because a text
     * that fits one SMS is sent without a counter.
     *
     * Components: space (1) + '(' (1) + digits(n) + '/' (1) + digits(m) + ')' (1) = 4 + digits.
     * Counted in septets for GSM mode / UTF-16 code units for UCS-2 mode (ASCII chars are
     * 1 in both). Spec line 13.
     */
    private fun suffixCost(n: Int, m: Int): Int = if (m == 1) 0 else 4 + digits(n) + digits(m)

    private fun digits(x: Int): Int {
        require(x >= 0) { "digits of negative not supported: $x" }
        var v = x
        var d = 1
        while (v >= 10) {
            v /= 10
            d++
        }
        return d
    }

    companion object {
        /** Max pieces allowed (spec line 11). */
        const val MAX_PIECES: Int = 20

        /** GSM-7 mode budget: 160 septets total for payload + counter (spec line 7). */
        const val GSM_BUDGET: Int = 160

        /** UCS-2 mode budget: 70 UTF-16 code units total for payload + counter (spec line 8). */
        const val UCS2_BUDGET: Int = 70

        /**
         * Last-units window size for whitespace-run-end preference (spec addendum 29).
         * Units are septets in GSM mode, UTF-16 code units in UCS-2 mode.
         */
        const val WINDOW_UNITS: Int = 20
    }
}