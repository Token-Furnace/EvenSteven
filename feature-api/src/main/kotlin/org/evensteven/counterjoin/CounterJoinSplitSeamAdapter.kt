package org.evensteven.counterjoin

/**
 * Adapter wiring [CounterJoinSplitSeam] to the frozen split/offer slices:
 * [CounterJoinSplitter] backs [planPieces], [CounterJoinOffer] backs [analysis].
 *
 * Spec refs:
 *  - COUNTER-JOIN-spec.md lines 7-13 (sending: counter pieces "(n/m)", m <= 20,
 *    refusal message on the 20-piece cap) and lines 26-33 (bit-perfect payload;
 *    the splitter's body is payload + " " + counter, nothing else added).
 *  - CounterJoinSplitSeam.kt lines 12-17 (seam contract).
 *  - SplitResult Ok/Refused in CounterJoinSplitter.kt lines 27-37;
 *    Piece.body = payload + " " + counter (CounterJoinSplitter.kt line 19).
 *  - OfferAnalysis candidates/piecesBefore/piecesAfter/changesEncoding in
 *    CounterJoinOffer.kt lines 13-25.
 *
 * Semantics are exactly as specified: zero additions, zero normalization.
 * Pure Kotlin stdlib only - zero Android/engine imports.
 */
class CounterJoinSplitSeamAdapter : CounterJoinSplitSeam {

    /**
     * Split [text] into counter pieces via [CounterJoinSplitter.split].
     *
     * Spec lines 7-13: on Ok, bodies are Piece.body = payload + " " + "(n/m)",
     * counters n=1..m, m at most 20. On Refused, reason is the splitter's clear
     * message naming the 20-piece cap (spec line 11).
     */
    override fun planPieces(text: String): Plan {
        val r = CounterJoinSplitter().split(text)
        return when (r) {
            is SplitResult.Ok -> Plan.Pieces(r.pieces.map { it.body })
            is SplitResult.Refused -> Plan.Refused(reason = r.message)
        }
    }

    /**
     * Encoding analysis for the offer via [CounterJoinOffer.analyze] (spec line 10).
     *
     * Returns null when no replacement changes the encoding
     * (!a.changesEncoding). Otherwise applies every candidate mapping in
     * candidates' first-appearance order, sequentially replaceAll
     * (Kotlin String.replace replaces ALL occurrences), exactly as
     * CounterJoinOffer.analyze does internally, and returns the FULL replaced
     * text (never partial) with sendsAsNPieces = piecesAfter (null when the
     * after-split was refused, i.e. piecesAfter < 0) and
     * insteadOfMPieces = piecesBefore (0 when the before-split was refused,
     * i.e. piecesBefore < 0).
     */
    override fun analysis(text: String): Analysis? {
        val a = CounterJoinOffer.analyze(text)
        if (!a.changesEncoding) return null

        // Apply every candidate mapping in first-appearance order,
        // sequentially replaceAll (all occurrences), mirroring
        // CounterJoinOffer.analyze (CounterJoinOffer.kt lines 69-72).
        var replaced = text
        for (c in a.candidates) {
            replaced = replaced.replace(c.from, c.to)
        }

        return Analysis(
            sendsAsNPieces = if (a.piecesAfter < 0) null else a.piecesAfter,
            insteadOfMPieces = if (a.piecesBefore < 0) 0 else a.piecesBefore,
            replacement = replaced,
        )
    }
}
