package org.evensteven.counterjoin

/**
 * Seam between the pacing slice (this file) and the splitter slice
 * (feature-api CounterJoinSplitter, branch counter-join/split).
 *
 * The pacing coordinator wiring calls this seam; the split slice's
 * CounterJoinSplitter is expected to back it (adapter wiring is an open
 * item for the lane lead's merge). Until wired the default provider returns
 * null and the plain SIP line send path stays the legacy single send.
 */
interface CounterJoinSplitSeam {
    /** Split [text] into counter pieces; Refused when over the m=20 cap (clear message in [reason]). */
    fun planPieces(text: String): Plan
    /** Encoding analysis for the offer; null when no replacement changes the encoding. */
    fun analysis(text: String): Analysis?
}

sealed class Plan {
    data class Pieces(val bodies: List<String>) : Plan()
    data class Refused(val reason: String) : Plan()
}

data class Analysis(val sendsAsNPieces: Int?, val insteadOfMPieces: Int, val replacement: String?) {
    /** Worth asking the user: the plain text leaves in fewer pieces than a sendable original. */
    val savesPieces: Boolean
        get() = replacement != null && sendsAsNPieces != null && sendsAsNPieces < insteadOfMPieces
}
