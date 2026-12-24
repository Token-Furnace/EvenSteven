package org.evensteven.counterjoin

/**
 * Receiving-side core for the "(n/m)" counter join (counter-join #747).
 *
 * Pure, engine-neutral, JVM-only: no Android or SIP/engine imports.  The functions
 * here are a presentation layer over stored rows; they never mutate a row and never
 * delete anything.  A completed join is therefore reversible: the [JoinedSet] still
 * names every original piece row id, and the piece rows themselves remain stored.
 *
 * Contract (see RULES.md):
 *  - Candidate body: ends with ` ?\((\d{1,2})/(\d{1,2})\)$`, numeric bounds
 *    1 <= n <= m <= 20 and m >= 2.  The match is anchored at the very end of the
 *    body (the optional single U+0020 before the parens is part of the matched
 *    suffix; any other whitespace before the counter is payload).
 *  - [joinPresentation] processes incoming rows in stable ascending `timestampMs`
 *    order (ties keep input order), keyed by (sender, line, m).
 *  - A set completes when pieces 1..m arrive in order, exactly once each, and
 *    every consecutive arrival is within 120000 ms.  It then becomes one [JoinItem.Joined]
 *    at the piece-1 row's position, with byte-identical text = concatenation of
 *    the piece payloads in n order and the piece-1 timestamp.
 *  - Incomplete sets never join; their pieces stay individual, counters visible.
 */

data class JoinRow(
    val id: String,
    val sender: String,
    val line: String,
    val body: String,
    val timestampMs: Long,
    val incoming: Boolean = true,
)

data class Counter(val n: Int, val m: Int)

data class CounterSplit(val counter: Counter, val payload: String)

data class JoinedSet(
    val pieceRowIds: List<String>,
    val text: String,
    val timestampMs: Long,
)

sealed interface JoinItem {
    data class Message(val rowId: String) : JoinItem
    data class Joined(val set: JoinedSet) : JoinItem
}

/**
 * ` ?\((\d{1,2})/(\d{1,2})\)$` with the counter bounds applied.
 *
 * Java/Kotlin `$` can also match before a final line terminator, so the match is
 * additionally required to end exactly at the end of the body.  That keeps a
 * trailing newline/CR after the counter from being mistaken for the counter and
 * keeps the joiner from trimming or normalising anything.
 */
private val COUNTER_END = Regex(" ?\\(([0-9]{1,2})/([0-9]{1,2})\\)$")

private data class ParsedCounter(
    val counter: Counter,
    val suffix: String,
    val payload: String,
)

private fun parseCounter(body: String): ParsedCounter? {
    val match = COUNTER_END.find(body) ?: return null
    // `$` in Java may match before a final line terminator: require the very end.
    if (match.range.last != body.length - 1) return null

    val n = match.groupValues[1].toIntOrNull() ?: return null
    val m = match.groupValues[2].toIntOrNull() ?: return null

    // 1 <= n <= m <= 20 and m >= 2.  Leading zeros are numeric ("(01/02)" == 1/2).
    if (n < 1 || n > 20 || m < 2 || m > 20 || n > m) return null

    val suffix = body.substring(match.range)
    return ParsedCounter(
        counter = Counter(n, m),
        suffix = suffix,
        payload = body.substring(0, match.range.first),
    )
}

/**
 * The counter at the end of [body], or null when [body] is not a candidate.
 *
 * Candidates require 1 <= n <= m <= 20 and m >= 2.  " (1/2)" and " (01/02)"
 * both parse; a body that does not end in a valid counter (including m == 1,
 * n == 0, n > m, m > 20, or a counter not at the very end) returns null.
 */
fun counterOf(body: String): Counter? = parseCounter(body)?.counter

/**
 * The counter and payload of [body], or null when [body] is not a candidate.
 *
 * [CounterSplit.payload] is the body with exactly the matched suffix removed:
 * one space plus the counter when that space is part of the match, otherwise
 * just the counter.  Whitespace before the counter is not trimmed; it stays in
 * the payload.  An empty payload is allowed.
 */
fun splitCounter(body: String): CounterSplit? {
    val parsed = parseCounter(body) ?: return null
    return CounterSplit(counter = parsed.counter, payload = parsed.payload)
}

/**
 * The exact text that would be removed from the end of [body] to obtain a
 * payload: one U+0020 plus the counter when the optional space is present,
 * otherwise the counter alone.  Null when [body] is not a candidate.
 */
fun counterSuffix(body: String): String? = parseCounter(body)?.suffix

private data class SetKey(
    val sender: String,
    val line: String,
    val m: Int,
)

private class JoinPiece(
    val row: JoinRow,
    val n: Int,
    val payload: String,
) {
    var joined = false
}

private data class OpenSet(
    val pieces: LinkedHashMap<Int, JoinPiece>,
    var lastArrivalMs: Long,
)

/** Maximum allowed gap between consecutive arrivals of one open set. */
private const val JOIN_WINDOW_MS = 120_000L

/**
 * Joins what the in-order rule left over, from one sender on one line with one
 * m. A run is a stretch of [pieces] with no gap over 120000 ms and no set that
 * was joined in order inside it. From the start of a run, m pieces join when
 * they are 1..m exactly once each and the next piece of the run, if any, is a
 * piece 1 — unless the chunk itself starts with a piece 1. A chunk that starts
 * with piece 1 and is immediately followed by another piece 1 is ambiguous:
 * the following piece 1 may belong to a complete out-of-order next text whose
 * other pieces are already inside the chunk (for example A loses its middle
 * piece and B arrives as 2, 1, 3, which would otherwise join permanently as
 * A's first piece, B's second and A's last). Any other neighbour could belong
 * to the same text, so from there on the run stays individual.
 */
private fun joinOutOfOrder(pieces: List<JoinPiece>, m: Int, complete: (List<JoinPiece>) -> Unit) {
    val runs = mutableListOf<MutableList<JoinPiece>>()
    var previous: JoinPiece? = null
    for (piece in pieces) {
        val before = previous
        previous = piece
        if (piece.joined) continue
        val continues = before != null && !before.joined &&
            piece.row.timestampMs - before.row.timestampMs <= JOIN_WINDOW_MS
        if (continues) runs.last().add(piece) else runs.add(mutableListOf(piece))
    }
    for (run in runs) {
        var from = 0
        while (from + m <= run.size) {
            val set = run.subList(from, from + m)
            val next = run.getOrNull(from + m)
            if (set.distinctBy { it.n }.size != m ||
                (next != null && (next.n != 1 || set.first().n == 1))
            ) break
            complete(set)
            from += m
        }
    }
}

/**
 * Presentation of [rows] for the counter join.
 *
 * Incoming rows are processed in stable ascending `timestampMs` order (ties keep
 * input order); non-candidate rows and rows with [JoinRow.incoming] == false
 * never open or join a set and stay individual [JoinItem.Message]s.  For each
 * (sender, line, m) key, at most one
 * set is open.  Rules (#747: "Join ONLY ... pieces 1..m exactly once each", "Never guess"):
 *  - Pieces that arrive as 1, 2 ... m, at most 120000 ms apart, join. Piece 1
 *    always starts a new set.
 *  - What is left joins in any order of arrival, see [joinOutOfOrder], when no
 *    other piece competes for the place. Everything else stays individual.
 *
 * The wire format has no message id. A set joined out of order is therefore
 * taken apart again when a later piece shows that it belonged to another text:
 * this function looks at all rows every time and keeps no memory.
 *
 * When a set holds exactly pieces 1..m once, it is removed from the open sets
 * and emitted later as one [JoinItem.Joined] placed at the piece-1 row's
 * position, with [JoinedSet.text] equal to the concatenation of the payloads in
 * n order (byte-identical to the original text when the pieces came from the
 * splitter) and [JoinedSet.timestampMs] equal to the piece-1 timestamp.  The
 * other piece rows are replaced by that single item; rows between the pieces
 * keep their relative order around it.  Incomplete sets produce no joined item
 * and leave their pieces untouched.
 */
fun joinPresentation(rows: List<JoinRow>): List<JoinItem> {
    val ordered = rows.sortedWith(compareBy { it.timestampMs })

    val open = LinkedHashMap<SetKey, OpenSet>()
    val completed = mutableListOf<JoinedSet>()
    val arrivals = LinkedHashMap<SetKey, MutableList<JoinPiece>>()

    fun complete(pieces: Collection<JoinPiece>) {
        val inOrder = pieces.sortedBy { it.n }
        inOrder.forEach { it.joined = true }
        completed.add(
            JoinedSet(
                pieceRowIds = inOrder.map { it.row.id },
                text = inOrder.joinToString("") { it.payload },
                timestampMs = inOrder.first().row.timestampMs,
            )
        )
    }

    for (row in ordered) {
        if (!row.incoming) continue

        val parsed = parseCounter(row.body) ?: continue
        val (n, m) = parsed.counter
        val key = SetKey(row.sender, row.line, m)
        val piece = JoinPiece(row, n, parsed.payload)
        arrivals.getOrPut(key) { mutableListOf() }.add(piece)

        if (n == 1) {
            open[key] = OpenSet(linkedMapOf(1 to piece), row.timestampMs)
            continue
        }

        val current = open[key] ?: continue
        val isNext = n == current.pieces.size + 1
        if (!isNext || row.timestampMs - current.lastArrivalMs > JOIN_WINDOW_MS) {
            open.remove(key)
            continue
        }

        current.pieces[n] = piece
        current.lastArrivalMs = row.timestampMs

        if (n == m) {
            complete(current.pieces.values)
            open.remove(key)
        }
    }

    for ((key, pieces) in arrivals) joinOutOfOrder(pieces, key.m, ::complete)

    // Map each completed set by its piece-1 row and collect the other piece rows.
    val joinedByFirstRow = HashMap<String, JoinedSet>(completed.size * 2)
    val otherPieceIds = HashSet<String>()
    for (set in completed) {
        joinedByFirstRow[set.pieceRowIds.first()] = set
        for (id in set.pieceRowIds.drop(1)) otherPieceIds.add(id)
    }

    val result = ArrayList<JoinItem>(ordered.size)
    for (row in ordered) {
        if (row.id in otherPieceIds) continue
        val set = joinedByFirstRow[row.id]
        if (set != null) {
            result.add(
                JoinItem.Joined(
                    JoinedSet(set.pieceRowIds, set.text, set.timestampMs)
                )
            )
        } else {
            result.add(JoinItem.Message(row.id))
        }
    }
    return result
}