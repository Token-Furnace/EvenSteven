package org.evensteven.counterjoin
/**
 * Offer-once analysis for the counter-join splitter (spec line 10).
 *
 * Detects replaceable curly quotes, long dashes and similar characters that can
 * be replaced with plain GSM-7 equivalents, reporting piece counts before/after
 * and whether the replacement changes the message encoding.
 */
enum class Encoding { GSM7, UCS2 }

data class Replacement(val from: String, val to: String)

data class OfferAnalysis(
    val candidates: List<Replacement>,
    val piecesBefore: Int,
    val piecesAfter: Int,
    val encodingBefore: Encoding,
    val encodingAfter: Encoding,
) {
    /**
     * True only when replacements actually turn a UCS-2 message into GSM-7.
     */
    val changesEncoding: Boolean =
        encodingBefore == Encoding.UCS2 && encodingAfter == Encoding.GSM7 && candidates.isNotEmpty()
}

object CounterJoinOffer {

    private data class Mapping(val from: String, val to: String)

    private val table: List<Mapping> = listOf(
        Mapping("\u2018", "'"),
        Mapping("\u2019", "'"),
        Mapping("\u201C", "\""),
        Mapping("\u201D", "\""),
        Mapping("\u2013", "-"),
        Mapping("\u2014", "--"),
        Mapping("\u2010", "-"),
        Mapping("\u2011", "-"),
        Mapping("\u2012", "-"),
        Mapping("\u2212", "-"),
        Mapping("\u2026", "..."),
        Mapping("\u201A", ","),
        Mapping("\u201E", "\""),
        Mapping("\u2039", "<"),
        Mapping("\u203A", ">"),
        Mapping("\u00AB", "<<"),
        Mapping("\u00BB", ">>"),
    )

    /**
     * Analyse [text] for replaceable non-GSM characters and their impact on
     * piece counts and encoding.
     */
    fun analyze(text: String): OfferAnalysis {
        // Candidates in order of first appearance in the text.
        val candidates = mutableListOf<Replacement>()
        val seen = mutableSetOf<String>()
        for (cp in text.codePoints().toArray()) {
            val ch = String(Character.toChars(cp))
            val mapping = table.firstOrNull { it.from == ch }
            if (mapping != null && ch !in seen) {
                seen.add(ch)
                candidates.add(Replacement(mapping.from, mapping.to))
            }
        }

        // Apply every candidate to every occurrence.
        var replaced = text
        for (c in candidates) {
            replaced = replaced.replace(c.from, c.to)
        }

        val piecesBefore = toSize(CounterJoinSplitter().split(text))
        val piecesAfter = toSize(CounterJoinSplitter().split(replaced))

        val encodingBefore =
            if (Gsm7.isGsm7Encodable(text)) Encoding.GSM7 else Encoding.UCS2
        val encodingAfter =
            if (Gsm7.isGsm7Encodable(replaced)) Encoding.GSM7 else Encoding.UCS2

        return OfferAnalysis(candidates, piecesBefore, piecesAfter, encodingBefore, encodingAfter)
    }

    private fun toSize(result: SplitResult): Int = when (result) {
        is SplitResult.Ok -> result.pieces.size
        is SplitResult.Refused -> -1
    }
}
